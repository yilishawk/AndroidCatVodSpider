package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 豆瓣展示 + Wsyzy 播放合并站点：
 * 首页/分类/搜索走豆瓣 frodo 接口（现有 apikey + 微信小程序 UA，无需 _sig，2026-12-25 实测）；
 * 详情点击时用片名+年份去 Wsyzy 搜索匹配，再走 Wsyzy 详情（主源+6副源补线路）与播放。
 */
public class DoubanWsyzy extends Spider {

    private final String siteUrl = "https://frodo.douban.com/api/v2";
    private final String apikey = "?apikey=0ac44ae016490db2204ce0a042db2916";
    private final Wsyzy wsyzy = new Wsyzy();
    // 片名|年份 -> Wsyzy 主源 id，避免重复点击重复搜索
    private static final ConcurrentHashMap<String, String> MATCH_CACHE = new ConcurrentHashMap<>();
    // 详情结果短缓存（3 分钟）：重复点击秒开，集数更新延迟最多 3 分钟
    private static final ConcurrentHashMap<String, String[]> DETAIL_CACHE = new ConcurrentHashMap<>();

    // ---- 详情二次刷新补线路（b6 壳子协议，只在本类实现，不动 Wsyzy.java）----
    // 壳子支持时：详情只带主线路先返回，vod 对象带 "b6_progressive":"<token>"，
    // 副源后台并行收集，壳子轮询 progressiveLines(token) 取增量组：
    // {"done":bool,"vod_play_from":"组A$$$组B","vod_play_url":"...$$$..."}（只含新增组）。
    // 壳子不支持时退回现状：走 wsyzy.detailContent 等齐副源（4.5s 截止）一次性返回。
    // 主源接口与 Wsyzy 相同（jjzyapi）；副源列表与 Wsyzy 内置 SOURCES 保持一致自带一份，
    // 配置 ext 的 sources 在 init 里同步解析（与 Wsyzy.init 同格式），两边副源一致。
    private static final String WSZY_MAIN_API = "http://caiji.jjzyapi.com/api.php/provide/vod";
    private static final int PROGRESSIVE_PAGE_TIMEOUT_MS = 4500;
    private static final int PROGRESSIVE_MAX_PAGES = 4;
    // 单个副源搜索总时限：慢源（如备暴风逐页超时）到点即放弃，不拖轮询 done；
    // 第一页超时/失败更直接放弃该源，不再等后续页、不查 3-4 页
    private static final long PROGRESSIVE_SRC_TIMEOUT_MS = 6000;
    // 后台收集安全截止：超过则 progressiveLines 报 done=true，慢源放弃（正常远早于此完成）
    private static final long PROGRESSIVE_DEADLINE_MS = 30000;
    // session 保留时长：done 后仍保留，迟到的轮询还能取走增量；过期清理防泄漏
    private static final long PROGRESSIVE_KEEP_MS = 120000;
    // 静态注册表：壳子可能用新实例调 progressiveLines，不能绑实例字段
    private static final ConcurrentHashMap<String, ProgressiveSession> PROGRESSIVE_SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicLong PROGRESSIVE_SEQ = new AtomicLong();
    private static volatile Boolean progressiveSupportedCache = null;

    private enum SearchMode { PROVIDE_VOD, SUGGEST, APIJSON_DETAIL }

    private static final ExtraSource[] PROGRESSIVE_SOURCES = {
            new ExtraSource("备芒果", "https://caiji.mgzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备巨浪", "https://api.juliang.live/api/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备电影天堂", "https://api.dyttcj.com/api.php/provide/vod/from/dyttm3u8", SearchMode.PROVIDE_VOD),
            new ExtraSource("备1080资源", "https://api.yyzy-tv.vip/inc/apijson.php", SearchMode.PROVIDE_VOD),
            new ExtraSource("备暴风", "https://bfzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备红牛", "https://www.hongniuzy2.com/api.php/provide/vod/from/hnm3u8", SearchMode.PROVIDE_VOD),
    };
    // 必须在 PROGRESSIVE_SOURCES 之后声明，否则静态初始化先拿到 null
    private static volatile ExtraSource[] progressiveSources = PROGRESSIVE_SOURCES;

    // ---- 谁排第一谁做主线路（b6 壳子协议）----
    // 壳子在 detailContent 前反射调用 b6SetFlagOrder(json)，json 为用户自定义线路名顺序
    // 数组，如 ["备暴风","jjm3u8"] 或 ["[备暴风]bfzym3u8","jjm3u8"]（壳子存的实际线路名）。
    // 排第一的源做主搜索/详情先返回，其余源（含原主源 jjm3u8）后台渐进补；
    // 排第一的源没匹配/失败自动退下一家做主。没传顺序（别的壳子）退回 jjm3u8 主源现有行为。
    // 静态字段：壳子 JarLoader 虽按 siteKey 缓存实例，但设置与详情未必同一实例，
    // 静态保存最稳妥；壳子每次详情前都会调用，空数组即清除，不留过期顺序。
    private static volatile List<String> flagOrder = new ArrayList<>();
    // 原主源也包装成一个源参与排序：label 即其线路名 jjm3u8，线路不加 [label] 前缀
    private static final ExtraSource MAIN_SOURCE =
            new ExtraSource("jjm3u8", WSZY_MAIN_API, SearchMode.PROVIDE_VOD, "", true);

    private static class ExtraSource {
        final String label;
        final String baseUrl;
        final SearchMode mode;
        final String detailPath;
        final boolean main;

        ExtraSource(String label, String baseUrl, SearchMode mode) {
            this(label, baseUrl, mode, "");
        }

        ExtraSource(String label, String baseUrl, SearchMode mode, String detailPath) {
            this(label, baseUrl, mode, detailPath, false);
        }

        ExtraSource(String label, String baseUrl, SearchMode mode, String detailPath, boolean main) {
            this.label = label;
            this.baseUrl = baseUrl;
            this.mode = mode;
            this.detailPath = detailPath == null ? "" : detailPath;
            this.main = main;
        }
    }

    private static class ExtraResult {
        final String label;
        final List<String[]> lines;
        final JSONObject vod;
        ExtraResult(String label, List<String[]> lines, JSONObject vod) {
            this.label = label; this.lines = lines; this.vod = vod;
        }
    }

    // 按 flag 顺序选出的主源及其线路，background 为排在其后、后台渐进补的源
    private static class Winner {
        final ExtraSource src;
        final JSONObject item;
        final List<String[]> lines;
        final List<ExtraSource> background;
        final String title;
        final String year;
        final String typeName;
        Winner(ExtraSource src, JSONObject item, List<String[]> lines, List<ExtraSource> background,
               String title, String year, String typeName) {
            this.src = src; this.item = item; this.lines = lines; this.background = background;
            this.title = title; this.year = year; this.typeName = typeName;
        }
    }

    // 一次渐进详情的后台收集状态；pending/remaining 读写都持 session 锁，
    // 保证「取走增量」与「报 done」之间不丢已完成组（先入队再减 remaining，且同锁）。
    private static class ProgressiveSession {
        final String token;
        final String title;
        final long createdAt;
        final int total;
        int remaining;
        final List<String[]> pending = new ArrayList<>();
        ExecutorService pool;
        // 主源在后台补时按已知 id 直取详情，不再按片名搜索（精确匹配可能搜不到）
        String mainMatchId;

        ProgressiveSession(String token, String title, int total) {
            this.token = token;
            this.title = title;
            this.createdAt = System.currentTimeMillis();
            this.total = total;
            this.remaining = total;
        }
    }

    private Map<String, String> getHeader() {
        Map<String, String> header = new HashMap<>();
        header.put("Host", "frodo.douban.com");
        header.put("Connection", "Keep-Alive");
        header.put("Referer", "https://servicewechat.com/wx2f9b06c1de1ccfca/84/page-frame.html");
        header.put("User-Agent", "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/53.0.2785.143 Safari/537.36 MicroMessenger/7.0.9.501 NetType/WIFI MiniProgramEnv/Windows WindowsWechat");
        return header;
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        // ext 透传给 Wsyzy：可在配置里加采集副源，格式见 Wsyzy.init 注释
        wsyzy.init(context, extend);
        // 渐进副源同步解析同一份 ext sources，保证与 Wsyzy 副源一致
        progressiveSources = PROGRESSIVE_SOURCES;
        if (extend == null || !extend.trim().startsWith("{")) return;
        try {
            JSONObject ext = new JSONObject(extend);
            JSONArray arr = ext.optJSONArray("sources");
            if (arr == null || arr.length() == 0) return;
            List<ExtraSource> list = new ArrayList<>();
            if (!ext.optBoolean("replaceSources", false)) list.addAll(Arrays.asList(PROGRESSIVE_SOURCES));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", o.optString("name", "备源" + (i + 1)));
                String url = o.optString("url", o.optString("baseUrl"));
                if (url.isEmpty()) continue;
                SearchMode mode = SearchMode.PROVIDE_VOD;
                try { mode = SearchMode.valueOf(o.optString("mode", "PROVIDE_VOD").toUpperCase()); }
                catch (Exception e) {
                    SpiderDebug.log("[Wsyzy] progressive ext mode invalid label=" + label + " err=" + e.getMessage());
                }
                list.add(new ExtraSource(label, url, mode, o.optString("detailPath")));
            }
            progressiveSources = list.toArray(new ExtraSource[0]);
            SpiderDebug.log("[Wsyzy] progressive sources=" + progressiveSources.length + " (ext appended)");
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive ext parse failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            progressiveSources = PROGRESSIVE_SOURCES;
        }
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        List<Class> classes = new ArrayList<>();
        List<String> typeIds = Arrays.asList("tv_domestic", "tv_american", "tv_japanese", "tv_korean", "tv_animation",
                "hot_gaia", "tv_hot", "show_hot", "movie", "tv", "rank_list_movie", "rank_list_tv");
        List<String> typeNames = Arrays.asList("国产剧", "欧美剧", "日剧", "韩剧", "动画",
                "热门电影", "热播剧集", "热播综艺", "电影筛选", "电视筛选", "电影榜单", "电视剧榜单");
        for (int i = 0; i < typeIds.size(); i++) classes.add(new Class(typeIds.get(i), typeNames.get(i)));
        List<Vod> list = new ArrayList<>();
        try {
            String recommendUrl = siteUrl + "/subject_collection/subject_real_time_hotest/items" + apikey + "&start=0&count=20";
            JSONObject jsonObject = new JSONObject(OkHttp.string(recommendUrl, getHeader()));
            list = parseVodListFromJSONArray(jsonObject.optJSONArray("subject_collection_items"));
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] home recommend failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return Result.string(classes, list, filter ? buildFilters() : null);
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        if (extend == null) extend = new HashMap<>();
        String sort = extend.get("sort") == null ? "T" : extend.get("sort");
        String tags = URLEncoder.encode(getTags(extend), "UTF-8");
        int start = (Integer.parseInt(pg) - 1) * 20;
        String cateUrl;
        String itemKey = "items";
        switch (tid) {
            case "hot_gaia":
                sort = extend.get("sort") == null ? "recommend" : extend.get("sort");
                String area = extend.get("area") == null ? "全部" : extend.get("area");
                cateUrl = siteUrl + "/movie/hot_gaia" + apikey + "&sort=" + sort + "&area=" + URLEncoder.encode(area, "UTF-8") + "&start=" + start + "&count=20";
                break;
            case "tv_domestic":
            case "tv_american":
            case "tv_japanese":
            case "tv_korean":
            case "tv_animation":
                cateUrl = siteUrl + "/subject_collection/" + tid + "/items" + apikey + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "tv_hot":
                String type = extend.get("type") == null ? "tv_hot" : extend.get("type");
                cateUrl = siteUrl + "/subject_collection/" + type + "/items" + apikey + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "show_hot":
                String showType = extend.get("type") == null ? "show_hot" : extend.get("type");
                cateUrl = siteUrl + "/subject_collection/" + showType + "/items" + apikey + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "tv":
                cateUrl = siteUrl + "/tv/recommend" + apikey + "&sort=" + sort + "&tags=" + tags + "&start=" + start + "&count=20";
                break;
            case "rank_list_movie":
                String rankMovieType = extend.get("榜单") == null ? "movie_real_time_hotest" : extend.get("榜单");
                cateUrl = siteUrl + "/subject_collection/" + rankMovieType + "/items" + apikey + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "rank_list_tv":
                String rankTVType = extend.get("榜单") == null ? "tv_real_time_hotest" : extend.get("榜单");
                cateUrl = siteUrl + "/subject_collection/" + rankTVType + "/items" + apikey + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            default:
                cateUrl = siteUrl + "/movie/recommend" + apikey + "&sort=" + sort + "&tags=" + tags + "&start=" + start + "&count=20";
                break;
        }
        JSONObject object = new JSONObject(OkHttp.string(cateUrl, getHeader()));
        List<Vod> list = parseVodListFromJSONArray(object.optJSONArray(itemKey));
        int page = Integer.parseInt(pg);
        return Result.get().vod(list).page(page, Integer.MAX_VALUE, 20, Integer.MAX_VALUE).string();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        long t0 = System.currentTimeMillis();
        List<Vod> list = new ArrayList<>();
        try {
            String url = siteUrl + "/search" + apikey + "&q=" + URLEncoder.encode(key, "UTF-8")
                    + "&sort=relevance&count=20&start=0";
            JSONObject root = new JSONObject(OkHttp.string(url, getHeader()));
            JSONObject subjects = root.optJSONObject("subjects");
            JSONArray items = subjects == null ? null : subjects.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    String type = item.optString("target_type");
                    if (!"movie".equals(type) && !"tv".equals(type)) continue;
                    JSONObject target = item.optJSONObject("target");
                    if (target == null) continue;
                    String title = target.optString("title");
                    String year = target.optString("year");
                    String pic = target.optString("cover_url");
                    String remark = getRating(target);
                    if (!year.isEmpty()) remark = (remark.isEmpty() ? year : remark + " · " + year);
                    Vod vod = new Vod(makeId(type, target.optString("id"), title, year), title, pic, remark);
                    vod.setVodYear(year);
                    list.add(vod);
                }
            }
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] search failed key=" + key + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        SpiderDebug.log("[豆瓣] search key=" + key + " items=" + list.size() + " cost=" + (System.currentTimeMillis() - t0) + "ms");
        if (!list.isEmpty()) return Result.get().vod(list).string();
        // 豆瓣无结果/接口异常时降级 Wsyzy 搜索，保证全局搜索不空（其 vod_id 为纯数字，detail 直接委托）
        SpiderDebug.log("[豆瓣] search fallback wsyzy key=" + key);
        return wsyzy.searchContent(key, quick);
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        long t0 = System.currentTimeMillis();
        String id = ids == null || ids.isEmpty() ? "" : ids.get(0);
        // 纯数字 id（Wsyzy 降级搜索结果）：支持渐进则主线路先回+后台补副源，否则走 Wsyzy 详情等齐
        if (id.matches("\\d+")) {
            List<String> order = flagOrder;
            List<ExtraSource> ordered = orderedSources(order);
            if (!order.isEmpty() && !ordered.isEmpty() && !ordered.get(0).main) {
                // 副源排第一：先取主源详情拿到片名/年份/类型，再按顺序选主源
                JSONObject mainItem = fetchMainItem(id);
                if (mainItem != null) {
                    Winner winner = findWinner(mainItem.optString("vod_name"), mainItem.optString("vod_year"),
                            mainItem.optString("type_name"), ordered, id, mainItem);
                    if (winner != null) return buildWinnerDetail(winner, id);
                }
                SpiderDebug.log("[豆瓣] flag order ordered detail failed id=" + id + " fallback main");
            } else if (!order.isEmpty()) {
                SpiderDebug.log("[豆瓣] flag order=" + order + " main src=jjm3u8 id=" + id);
            }
            String progressive = tryProgressiveDetail(id, null);
            return progressive != null ? progressive : wsyzy.detailContent(ids);
        }

        String type = "movie", dbId = "", title = "", year = "";
        try {
            if (id.startsWith("db:")) {
                String[] parts = id.split(":", 5);
                type = parts.length > 1 ? parts[1] : "movie";
                dbId = parts.length > 2 ? parts[2] : "";
                title = parts.length > 3 ? URLDecoder.decode(parts[3], "UTF-8") : "";
                year = parts.length > 4 ? parts[4] : "";
            } else if (id.startsWith("msearch:")) {
                dbId = id.substring("msearch:".length());
            }
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] detail id parse failed id=" + id + " err=" + e.getMessage());
        }

        // 豆瓣元数据与候选匹配并行（片名/年份在 id 里时）；慢的是网络跳数，不是类数量
        String cacheKey = normalize(title) + "|" + year + "|" + type;
        String matchId = title.isEmpty() ? null : MATCH_CACHE.get(cacheKey);
        final String fTitle = title, fYear = year, fType = type, fDbId = dbId;
        // 谁排第一谁做主：副源排第一时，其主搜索与元数据/主源匹配并行，不串行等主源
        final List<String> order = flagOrder;
        final List<ExtraSource> ordered = orderedSources(order);
        final boolean extraFirst = !order.isEmpty() && !ordered.isEmpty() && !ordered.get(0).main;
        if (!order.isEmpty()) {
            SpiderDebug.log("[豆瓣] flag order=" + order + " candidates=" + sourceLabels(ordered)
                    + " title=" + title);
        }
        ExecutorService pool = Executors.newFixedThreadPool(3);
        Future<Winner> winnerFuture = (extraFirst && !title.isEmpty())
                ? pool.submit((Callable<Winner>) () -> findWinner(fTitle, fYear, typeNameOf(fType), ordered, null, null))
                : null;
        Future<JSONObject> metaFuture = pool.submit((Callable<JSONObject>) () -> {
            JSONObject m = fetchMeta(fType, fDbId);
            if (m == null && "movie".equals(fType)) m = fetchMeta("tv", fDbId);
            return m;
        });
        Future<String[]> matchFuture = (matchId == null && !title.isEmpty())
                ? pool.submit((Callable<String[]>) () -> matchWsyzy(fTitle, fYear, fType)) : null;
        JSONObject meta = null;
        String[] best = null;
        try { meta = metaFuture.get(10, TimeUnit.SECONDS); } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] meta wait failed: " + e.getClass().getSimpleName());
        }
        if (meta != null && title.isEmpty()) {
            title = meta.optString("title");
            if (year.isEmpty()) year = meta.optString("year");
            cacheKey = normalize(title) + "|" + year + "|" + type;
            matchId = MATCH_CACHE.get(cacheKey);
            if (matchId == null && !title.isEmpty()) best = matchWsyzy(title, year, type);
        } else if (matchFuture != null) {
            try { best = matchFuture.get(15, TimeUnit.SECONDS); } catch (Throwable e) {
                SpiderDebug.log("[豆瓣] match wait failed: " + e.getClass().getSimpleName());
            }
        }
        if (title.isEmpty()) {
            pool.shutdownNow();
            SpiderDebug.log("[豆瓣] detail no title id=" + id);
            return Result.error("豆瓣条目信息缺失，无法匹配资源");
        }
        String matchName = "", matchYear = "", matchType = "";
        if (matchId == null && best != null) {
            matchId = best[0]; matchName = best[1]; matchYear = best[2]; matchType = best.length > 3 ? best[3] : "";
            MATCH_CACHE.put(cacheKey, matchId);
        }
        // 副源排第一：取并行选主结果；片名来自元数据时（未并行）在此顺序选主。
        // 主源没匹配也不放弃：排第一的副源有片就能先返回，主源后台补/不补。
        if (extraFirst && !title.isEmpty()) {
            Winner winner = null;
            if (winnerFuture != null) {
                try { winner = winnerFuture.get(25, TimeUnit.SECONDS); } catch (Throwable e) {
                    SpiderDebug.log("[豆瓣] flag order winner wait failed: " + e.getClass().getSimpleName());
                }
            } else {
                winner = findWinner(title, year, typeNameOf(type), ordered, matchId, null);
            }
            if (winner == null && matchId == null) {
                // 排在主源之后的副源还没试过（并行阶段到主源就停了），主源又没匹配，补试它们
                winner = findWinner(title, year, typeNameOf(type), sourcesAfterMain(ordered), null, null);
            }
            if (winner != null) {
                String detail = buildWinnerDetail(winner, matchId);
                if (detail != null) {
                    String result = overlayMeta(detail, meta, title, year);
                    SpiderDebug.log("[豆瓣] detail done main src=" + winner.src.label + " title=" + title
                            + " cost=" + (System.currentTimeMillis() - t0) + "ms");
                    return result;
                }
            }
            SpiderDebug.log("[豆瓣] flag order extra-first failed title=" + title + " fallback main");
        }
        pool.shutdownNow();
        if (matchId == null) {
            SpiderDebug.log("[豆瓣] detail no match title=" + title + " year=" + year + " type=" + type + " cost=" + (System.currentTimeMillis() - t0) + "ms");
            Vod vod = new Vod(id, title, metaPic(meta), "资源站暂无此片");
            vod.setVodYear(year);
            applyMeta(vod, meta, false);
            return Result.get().vod(vod).msg("资源站暂无《" + title + "》，换个片名搜索试试").string();
        }
        SpiderDebug.log("[豆瓣] detail match title=" + title + " year=" + year + " type=" + type + " -> wsyzy id=" + matchId
                + (matchName.isEmpty() ? " (cache)" : " name=" + matchName + " year=" + matchYear + " typeName=" + matchType)
                + " cost=" + (System.currentTimeMillis() - t0) + "ms");

        String[] cached = DETAIL_CACHE.get(matchId);
        if (cached != null && cached[1].contains("b6_progressive")) {
            // 渐进详情不能走缓存：token 对应的后台 session 已消费/过期，副源永远补不回来
            DETAIL_CACHE.remove(matchId);
            cached = null;
            SpiderDebug.log("[Wsyzy] progressive detail cache bypass id=" + matchId);
        }
        if (cached != null && System.currentTimeMillis() - Long.parseLong(cached[0]) < 180000) {
            SpiderDebug.log("[豆瓣] detail cache hit id=" + matchId + " cost=" + (System.currentTimeMillis() - t0) + "ms");
            return cached[1];
        }
        // 支持渐进：主线路先回、副源后台补；不支持/渐进失败：wsyzy.detailContent 等齐全部线路。
        // 有 flag 顺序且副源排第一但已失败时，后台只补排在主源之后的源（之前的已试过没匹配）。
        if (!order.isEmpty() && !extraFirst) {
            SpiderDebug.log("[豆瓣] flag order main src=jjm3u8 title=" + title);
        }
        String detail = tryProgressiveDetail(matchId, extraFirst ? sourcesAfterMain(ordered) : null);
        if (detail == null) detail = wsyzy.detailContent(Arrays.asList(matchId));
        String result = overlayMeta(detail, meta, title, year);
        if (result != null && result.contains("vod_play_url") && !result.contains("b6_progressive")) {
            DETAIL_CACHE.put(matchId, new String[]{String.valueOf(System.currentTimeMillis()), result});
        }
        SpiderDebug.log("[豆瓣] detail done id=" + matchId + " cost=" + (System.currentTimeMillis() - t0) + "ms");
        return result;
    }

    /**
     * 壳子在 detailContent 前反射调用（非 Spider 基类方法）：保存用户自定义线路名顺序。
     * json 为线路名数组，如 ["备暴风","jjm3u8"] 或壳子存的实际线路名
     * ["[备暴风]bfzym3u8","jjm3u8"]，两种写法都认。空数组/null 清除顺序；
     * 解析失败保留旧顺序不崩。别的壳子不调用此方法，flagOrder 为空，走现有行为。
     */
    public void b6SetFlagOrder(String json) {
        try {
            List<String> names = new ArrayList<>();
            if (json != null && !json.trim().isEmpty()) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    String name = arr.optString(i).trim();
                    if (!name.isEmpty() && !names.contains(name)) names.add(name);
                }
            }
            flagOrder = names;
            SpiderDebug.log("[豆瓣] flag order=" + names);
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] flag order parse failed json=" + json + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + " keep=" + flagOrder);
        }
    }

    // 按 flag 顺序排源：排过的按顺序在前，未排过的保持原相对顺序（主源、副源列表序）追加。
    // 无顺序时原样返回（主源第一），即现有行为。
    private static List<ExtraSource> orderedSources(List<String> order) {
        List<ExtraSource> all = new ArrayList<>();
        all.add(MAIN_SOURCE);
        all.addAll(Arrays.asList(progressiveSources));
        if (order == null || order.isEmpty()) return all;
        final Map<ExtraSource, Integer> rank = new HashMap<>();
        for (ExtraSource src : all) {
            int r = Integer.MAX_VALUE;
            for (int i = 0; i < order.size(); i++) {
                if (nameMatchesSource(order.get(i), src)) { r = i; break; }
            }
            rank.put(src, r);
        }
        // Collections.sort 稳定排序；不用 List.sort/Comparator.comparingInt（API 24+，Android 6 没有）
        Collections.sort(all, new Comparator<ExtraSource>() {
            @Override
            public int compare(ExtraSource a, ExtraSource b) {
                int ra = rank.get(a), rb = rank.get(b);
                return ra < rb ? -1 : (ra == rb ? 0 : 1);
            }
        });
        return all;
    }

    // 线路名 -> 源：[备暴风]bfzym3u8 / 备暴风 都对应副源 label；
    // 裸线路名（jjm3u8 等主源原始组名）对应主源，与 vod_play_from 返回名称一致。
    private static boolean nameMatchesSource(String name, ExtraSource src) {
        if (name == null) return false;
        String n = name.trim();
        if (n.startsWith("[")) {
            int end = n.indexOf(']');
            if (end > 1) return !src.main && src.label.equals(n.substring(1, end).trim());
            return false;
        }
        if (src.main) return !isExtraLabel(n);
        return src.label.equals(n);
    }

    private static boolean isExtraLabel(String name) {
        for (ExtraSource src : progressiveSources) if (src.label.equals(name)) return true;
        return false;
    }

    private static List<ExtraSource> sourcesAfterMain(List<ExtraSource> ordered) {
        List<ExtraSource> out = new ArrayList<>();
        boolean after = false;
        for (ExtraSource src : ordered) {
            if (after) out.add(src);
            if (src.main) after = true;
        }
        return out;
    }

    private static String sourceLabels(List<ExtraSource> srcs) {
        StringBuilder sb = new StringBuilder();
        for (ExtraSource src : srcs) {
            if (sb.length() > 0) sb.append(',');
            sb.append(src.label);
        }
        return sb.toString();
    }

    private static String typeNameOf(String type) {
        return "movie".equals(type) ? "电影" : "电视剧";
    }

    // 豆瓣元数据覆盖详情 vod（保留渐进 token，否则壳子不会轮询补线路）
    private String overlayMeta(String detail, JSONObject meta, String title, String year) {
        if (detail == null || meta == null) return detail;
        try {
            JSONObject root = new JSONObject(detail);
            JSONArray list = root.optJSONArray("list");
            if (list != null && list.length() > 0) {
                JSONObject vod = list.getJSONObject(0);
                String progressiveToken = vod.optString("b6_progressive");
                applyMetaJson(vod, meta, title, year);
                if (!progressiveToken.isEmpty()) vod.put("b6_progressive", progressiveToken);
                return root.toString();
            }
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] detail meta overlay failed: " + e.getMessage());
        }
        return detail;
    }

    /**
     * 壳子轮询取增量线路组（反射调用，非 Spider 基类方法）。
     * 返回 {"done":bool,"vod_play_from":"组A$$$组B","vod_play_url":"...$$$..."}，
     * 只含自上次轮询以来新完成的组；全部副源完成（或过安全截止）时 done=true。
     * token 不认识（过期/已清理）也报 done=true 空组，壳子据此停止轮询，不崩。
     */
    public String progressiveLines(String token) {
        try {
            cleanupProgressiveSessions();
            ProgressiveSession session = token == null ? null : PROGRESSIVE_SESSIONS.get(token);
            if (session == null) {
                SpiderDebug.log("[Wsyzy] progressive poll unknown token=" + token + " done=true");
                return progressiveJson(true, new ArrayList<String[]>());
            }
            List<String[]> drained;
            boolean done;
            int remaining;
            synchronized (session) {
                drained = new ArrayList<>(session.pending);
                session.pending.clear();
                remaining = session.remaining;
                done = remaining <= 0
                        || System.currentTimeMillis() - session.createdAt > PROGRESSIVE_DEADLINE_MS;
            }
            if (done && remaining > 0) {
                SpiderDebug.log("[Wsyzy] progressive deadline token=" + token + " title=" + session.title
                        + " remaining=" + remaining + "/" + session.total + " done=true");
                ExecutorService pool = session.pool;
                if (pool != null) pool.shutdownNow();
            }
            SpiderDebug.log("[Wsyzy] progressive poll token=" + token + " title=" + session.title
                    + " groups=" + drained.size() + " remaining=" + remaining + "/" + session.total
                    + " done=" + done);
            return progressiveJson(done, drained);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive poll failed token=" + token + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return "{\"done\":true,\"vod_play_from\":\"\",\"vod_play_url\":\"\"}";
        }
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return wsyzy.playerContent(flag, id, vipFlags);
    }

    // 反射探测壳子支持：运行时 Spider 基类（壳子的类）有 b6ProgressiveSupported 且返回 true。
    // jar 编译期基类没有此方法，故不能直接调用；别的壳子没有此方法 -> false，退回等齐模式。
    // 只查父类链不查自身，避免本类同名方法误报。结果缓存（壳子进程内不变）。
    private boolean progressiveSupported() {
        Boolean cached = progressiveSupportedCache;
        if (cached != null) return cached;
        boolean supported = false;
        try {
            java.lang.Class<?> cls = getClass().getSuperclass();
            while (cls != null && !supported) {
                try {
                    Method m = cls.getDeclaredMethod("b6ProgressiveSupported");
                    m.setAccessible(true);
                    Object ret = Modifier.isStatic(m.getModifiers()) ? m.invoke(null) : m.invoke(this);
                    supported = Boolean.TRUE.equals(ret);
                    SpiderDebug.log("[Wsyzy] progressive probe " + cls.getName()
                            + ".b6ProgressiveSupported()=" + ret);
                } catch (NoSuchMethodException e) {
                    cls = cls.getSuperclass();
                }
            }
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive probe failed err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            supported = false;
        }
        SpiderDebug.log("[Wsyzy] progressive supported=" + supported);
        progressiveSupportedCache = supported;
        return supported;
    }

    // 按 flag 顺序依次试源选主：排第一的源先做主搜索/详情，没匹配/失败退下一家。
    // matchId 为 null（并行阶段主源匹配未出）时试到主源就停，返回 null 交主线程走主源路径；
    // 调用方在主源确无匹配后再用 sourcesAfterMain 补试主源之后的源。
    private Winner findWinner(String title, String year, String typeName,
                              List<ExtraSource> ordered, String matchId, JSONObject mainItem) {
        for (int i = 0; i < ordered.size(); i++) {
            ExtraSource src = ordered.get(i);
            List<ExtraSource> background = new ArrayList<>(ordered.subList(i + 1, ordered.size()));
            if (src.main) {
                if (matchId == null) {
                    SpiderDebug.log("[豆瓣] flag order main src=jjm3u8 deferred (match pending) title=" + title);
                    return null;
                }
                JSONObject item = mainItem != null ? mainItem : fetchMainItem(matchId);
                List<String[]> lines = item == null ? new ArrayList<String[]>() : mainLines(item);
                if (lines.isEmpty()) {
                    SpiderDebug.log("[豆瓣] flag order src=jjm3u8 no lines title=" + title + " next");
                    continue;
                }
                SpiderDebug.log("[豆瓣] flag order main src=jjm3u8 title=" + title + " lines=" + lines.size());
                return new Winner(src, item, lines, background, title,
                        item.optString("vod_year").isEmpty() ? year : item.optString("vod_year"),
                        item.optString("type_name").isEmpty() ? typeName : item.optString("type_name"));
            }
            ExtraResult r = searchExtra(src, title, year, typeName);
            if (r == null || r.lines.isEmpty()) {
                SpiderDebug.log("[豆瓣] flag order src=" + src.label + " no match title=" + title + " next");
                continue;
            }
            JSONObject item = r.vod;
            SpiderDebug.log("[豆瓣] flag order main src=" + src.label + " title=" + title
                    + " lines=" + r.lines.size() + " background=" + sourceLabels(background));
            return new Winner(src, item, r.lines, background, title,
                    item == null || item.optString("vod_year").isEmpty() ? year : item.optString("vod_year"),
                    item == null || item.optString("type_name").isEmpty() ? typeName : item.optString("type_name"));
        }
        SpiderDebug.log("[豆瓣] flag order no winner title=" + title + " candidates=" + sourceLabels(ordered));
        return null;
    }

    private JSONObject fetchMainItem(String matchId) {
        try {
            JSONObject root = new JSONObject(OkHttp.string(WSZY_MAIN_API + "?ac=detail&ids=" + matchId));
            JSONArray list = root.optJSONArray("list");
            if (list == null || list.length() == 0) {
                SpiderDebug.log("[Wsyzy] progressive main empty id=" + matchId);
                return null;
            }
            return list.getJSONObject(0);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive main fetch failed id=" + matchId + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private static List<String[]> mainLines(JSONObject item) {
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        splitPlayLines(item.optString("vod_play_from"), item.optString("vod_play_url"), fromList, urlList, null);
        List<String[]> lines = new ArrayList<>();
        for (int i = 0; i < fromList.size(); i++) lines.add(new String[]{fromList.get(i), urlList.get(i)});
        return lines;
    }

    // 渐进详情：自取主源详情只带主线路返回，副源后台收集。任何失败返回 null，调用方退回 wsyzy 等齐。
    // backgroundOverride 非 null 时只补这些源（flag 顺序下排在主源之后的源），可为空（主线路单独返回）。
    private String tryProgressiveDetail(String matchId, List<ExtraSource> backgroundOverride) {
        if (!progressiveSupported()) return null;
        try {
            List<ExtraSource> background = backgroundOverride != null
                    ? backgroundOverride : Arrays.asList(progressiveSources);
            if (backgroundOverride == null && background.isEmpty()) {
                SpiderDebug.log("[Wsyzy] progressive no extra sources id=" + matchId);
                return null;
            }
            JSONObject item = fetchMainItem(matchId);
            if (item == null) return null;
            List<String[]> lines = mainLines(item);
            if (lines.isEmpty()) {
                SpiderDebug.log("[Wsyzy] progressive main no direct lines id=" + matchId
                        + " title=" + item.optString("vod_name"));
                return null;
            }
            Winner winner = new Winner(MAIN_SOURCE, item, lines, background,
                    item.optString("vod_name"), item.optString("vod_year"), item.optString("type_name"));
            return buildWinnerDetail(winner, matchId);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive detail failed id=" + matchId + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // 主源线路先返回，其余源后台渐进补（壳子不支持渐进时同步等齐 4.5s 一次性返回）。
    // vod_id 优先用主源 matchId，避免换主源后历史/收藏按 vod_id 分裂。
    private String buildWinnerDetail(Winner winner, String matchId) {
        try {
            List<String[]> allLines = new ArrayList<>(winner.lines);
            String token = null;
            if (!winner.background.isEmpty()) {
                ExtraSource[] bg = winner.background.toArray(new ExtraSource[0]);
                if (progressiveSupported()) {
                    token = startProgressive(bg, winner.title, winner.year, winner.typeName, matchId);
                } else {
                    allLines.addAll(collectSync(bg, winner.title, winner.year, winner.typeName, matchId));
                }
            }
            JSONObject item = winner.item;
            List<String> fromList = new ArrayList<>();
            List<String> urlList = new ArrayList<>();
            for (String[] pair : allLines) { fromList.add(pair[0]); urlList.add(pair[1]); }
            JSONObject vod = new JSONObject();
            vod.put("vod_id", matchId != null ? matchId : (item == null ? "" : item.optString("vod_id")));
            vod.put("vod_name", item == null || item.optString("vod_name").isEmpty()
                    ? winner.title : item.optString("vod_name"));
            vod.put("vod_pic", item == null ? "" : item.optString("vod_pic"));
            vod.put("type_name", item == null ? winner.typeName : item.optString("type_name"));
            vod.put("vod_year", item == null ? winner.year : item.optString("vod_year"));
            vod.put("vod_area", item == null ? "" : item.optString("vod_area"));
            vod.put("vod_director", item == null ? "" : item.optString("vod_director"));
            vod.put("vod_actor", item == null ? "" : item.optString("vod_actor"));
            vod.put("vod_remarks", item == null ? "" : item.optString("vod_remarks"));
            vod.put("vod_content", item == null ? "" : item.optString("vod_content"));
            vod.put("vod_play_from", joinGroups(fromList));
            vod.put("vod_play_url", joinGroups(urlList));
            if (token != null) vod.put("b6_progressive", token);
            JSONObject result = new JSONObject();
            result.put("list", new JSONArray().put(vod));
            result.put("parse", 0);
            SpiderDebug.log("[Wsyzy] progressive detail title=" + winner.title + " main src=" + winner.src.label
                    + " mainLines=" + winner.lines.size() + " totalLines=" + allLines.size()
                    + " background=" + sourceLabels(winner.background) + " token=" + token + " via DoubanWsyzy");
            return result.toString();
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] flag order build detail failed main src=" + winner.src.label
                    + " title=" + winner.title + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // 壳子不支持渐进时的等齐收集：复用后台 session，同步等到全部完成或 4.5s 截止
    private List<String[]> collectSync(ExtraSource[] srcs, String title, String year,
                                       String typeName, String matchId) {
        List<String[]> out = new ArrayList<>();
        String token = startProgressive(srcs, title, year, typeName, matchId);
        ProgressiveSession session = PROGRESSIVE_SESSIONS.get(token);
        if (session == null) return out;
        long deadline = System.currentTimeMillis() + PROGRESSIVE_PAGE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            synchronized (session) {
                out.addAll(session.pending);
                session.pending.clear();
                if (session.remaining <= 0) break;
            }
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (session) {
            out.addAll(session.pending);
            session.pending.clear();
        }
        PROGRESSIVE_SESSIONS.remove(token);
        ExecutorService pool = session.pool;
        if (pool != null) pool.shutdownNow();
        SpiderDebug.log("[豆瓣] flag order sync collect title=" + title + " groups=" + out.size());
        return out;
    }

    // 后台并行收集副源：完成一组即入队，progressiveLines 可立即取走；不阻塞详情返回。
    private String startProgressive(final ExtraSource[] srcs, final String title,
                                    final String year, final String typeName, String matchId) {
        cleanupProgressiveSessions();
        final String token = "b6p-" + System.currentTimeMillis() + "-" + PROGRESSIVE_SEQ.incrementAndGet();
        final ProgressiveSession session = new ProgressiveSession(token, title, srcs.length);
        session.mainMatchId = matchId;
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, srcs.length));
        session.pool = pool;
        PROGRESSIVE_SESSIONS.put(token, session);
        for (final ExtraSource src : srcs) {
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    List<String[]> lines = new ArrayList<>();
                    try {
                        if (src.main && session.mainMatchId != null) {
                            // 原主源后台补：按已知 id 直取详情，线路名保持 jjm3u8 原样不加前缀
                            JSONObject item = fetchMainItem(session.mainMatchId);
                            if (item != null) lines = mainLines(item);
                            SpiderDebug.log("[豆瓣] flag order background main src=jjm3u8 title=" + title
                                    + " lines=" + lines.size());
                        } else {
                            ExtraResult r = searchExtra(src, title, year, typeName);
                            if (r != null && r.lines != null) lines = r.lines;
                        }
                    } catch (Throwable e) {
                        SpiderDebug.log("[Wsyzy] progressive src failed src=" + src.label
                                + " title=" + title + " err=" + e.getClass().getSimpleName()
                                + ": " + e.getMessage());
                    }
                    int remaining;
                    synchronized (session) {
                        session.pending.addAll(lines);
                        session.remaining--;
                        remaining = session.remaining;
                    }
                    SpiderDebug.log("[Wsyzy] progressive src done src=" + src.label + " title=" + title
                            + " groups=" + lines.size() + " remaining=" + remaining + "/" + session.total
                            + " token=" + token);
                    if (remaining <= 0) {
                        ExecutorService p = session.pool;
                        if (p != null) p.shutdown();
                        SpiderDebug.log("[Wsyzy] progressive all done title=" + title + " token=" + token
                                + " cost=" + (System.currentTimeMillis() - session.createdAt) + "ms");
                    }
                }
            });
        }
        return token;
    }

    private String progressiveJson(boolean done, List<String[]> groups) throws Exception {
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        for (String[] pair : groups) {
            fromList.add(pair[0]);
            urlList.add(pair[1]);
        }
        JSONObject obj = new JSONObject();
        obj.put("done", done);
        obj.put("vod_play_from", joinGroups(fromList));
        obj.put("vod_play_url", joinGroups(urlList));
        return obj.toString();
    }

    private static String joinGroups(List<String> groups) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < groups.size(); i++) {
            if (i > 0) sb.append("$$$");
            sb.append(groups.get(i));
        }
        return sb.toString();
    }

    private void cleanupProgressiveSessions() {
        long now = System.currentTimeMillis();
        for (ProgressiveSession session : PROGRESSIVE_SESSIONS.values()) {
            if (now - session.createdAt > PROGRESSIVE_KEEP_MS) {
                // ConcurrentHashMap.remove(key,value) 是 API 24，Android 6 用旧写法
                if (PROGRESSIVE_SESSIONS.remove(session.token) == session) {
                    ExecutorService pool = session.pool;
                    if (pool != null) pool.shutdownNow();
                    SpiderDebug.log("[Wsyzy] progressive session expired token=" + session.token
                            + " title=" + session.title);
                }
            }
        }
    }

    // 副源匹配（与 Wsyzy.searchExtra 同逻辑自带一份）：同名候选按类型一致+年份一致打分选最优，
    // PROVIDE_VOD 用 ac=detail&wd= 一次拿搜索+线路，精确条目不在第1页时并行补查后续页。
    private static ExtraResult searchExtra(ExtraSource src, String title, String year, String typeName) {
        List<String[]> out = new ArrayList<>();
        long start = System.currentTimeMillis();
        String reason = "no-exact";
        JSONObject hitVod = null;
        // 主源线路不加 [label] 前缀（保持 jjm3u8 原名），副源加 [备X] 前缀
        String prefix = src.main ? null : src.label;
        try {
            String wd = URLEncoder.encode(title, "UTF-8");
            String target = normalize(title);
            String wantType = classifyType(typeName);
            if (src.mode == SearchMode.SUGGEST) {
                String suggestUrl = src.baseUrl + "/index.php/ajax/suggest.html?mid=1&wd=" + wd;
                JSONObject obj = new JSONObject(OkHttp.string(suggestUrl));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (!target.equals(normalize(it.optString("name")))) continue;
                        String detailBase = src.baseUrl + "/api.php/provide/vod" + src.detailPath;
                        JSONObject dObj = new JSONObject(OkHttp.string(detailBase + "?ac=detail&ids=" + it.optString("id")));
                        JSONArray dList = dObj.optJSONArray("list");
                        if (dList == null || dList.length() == 0) { reason = "detail-empty"; continue; }
                        JSONObject extraVod = dList.getJSONObject(0);
                        if (!typeOk(extraVod, wantType)) { reason = "type-reject:" + extraVod.optString("type_name"); continue; }
                        hitVod = extraVod;
                        addLines(out, extraVod, prefix);
                        reason = out.isEmpty() ? "lines-filtered" : "hit";
                        break;
                    }
                }
            } else {
                long deadline = start + PROGRESSIVE_SRC_TIMEOUT_MS;
                boolean[] firstPageFailed = new boolean[1];
                JSONObject best = searchExtraPages(src, wd, target, year, wantType, 1, 2, deadline, firstPageFailed);
                if (best == null && firstPageFailed[0]) {
                    // 第一页就超时/失败：该源大概率不可用，放弃，不再试 3-4 页拖尾
                    reason = "first-page-fail";
                } else if (best == null) {
                    best = searchExtraPages(src, wd, target, year, wantType, 3, PROGRESSIVE_MAX_PAGES, deadline, null);
                }
                if (best != null) {
                    if (best.optString("vod_play_url").isEmpty()) {
                        JSONObject dObj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&ids=" + best.optString("vod_id")));
                        JSONArray dList = dObj.optJSONArray("list");
                        if (dList != null && dList.length() > 0) best = dList.getJSONObject(0);
                    }
                    hitVod = best;
                    addLines(out, best, prefix);
                    reason = out.isEmpty() ? "lines-filtered" : "hit";
                }
            }
        } catch (Throwable e) {
            reason = "error:" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
        SpiderDebug.log("[Wsyzy] progressive extra src=" + src.label + " title=" + title + " lines=" + out.size()
                + " reason=" + reason + " cost=" + (System.currentTimeMillis() - start) + "ms");
        return new ExtraResult(src.label, out, hitVod);
    }

    // deadline 为该源总时限（绝对时间）；firstPageFailed 非 null 时回填第 1 页是否超时/失败，
    // 失败则放弃该源：同批后续页只收已返回的，未返回的直接取消，不再串行等满每页超时。
    private static JSONObject searchExtraPages(ExtraSource src, String wd, String target,
                                               String year, String wantType, int fromPage, int toPage,
                                               long deadline, boolean[] firstPageFailed) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, toPage - fromPage + 1));
        try {
            List<Future<JSONObject>> futures = new ArrayList<>();
            for (int pg = fromPage; pg <= toPage; pg++) {
                final int page = pg;
                futures.add(pool.submit((Callable<JSONObject>) () -> {
                    JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&wd=" + wd + "&pg=" + page));
                    return pickBest(obj.optJSONArray("list"), target, year, wantType);
                }));
            }
            JSONObject best = null;
            int bestScore = -1;
            boolean abandon = false;
            for (int i = 0; i < futures.size(); i++) {
                int page = fromPage + i;
                Future<JSONObject> f = futures.get(i);
                if (abandon && !f.isDone()) {
                    f.cancel(true);
                    continue;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    SpiderDebug.log("[Wsyzy] progressive extra src timeout src=" + src.label
                            + " page=" + page + " abandon");
                    if (page == 1 && firstPageFailed != null) firstPageFailed[0] = true;
                    break;
                }
                try {
                    JSONObject cand = f.get(Math.min(PROGRESSIVE_PAGE_TIMEOUT_MS, remain), TimeUnit.MILLISECONDS);
                    if (cand == null) continue;
                    int score = year.isEmpty() || cand.optString("vod_year").isEmpty() ? 0
                            : (year.equals(cand.optString("vod_year")) ? 10 : -10);
                    if (score > bestScore) { bestScore = score; best = cand; }
                } catch (Throwable e) {
                    SpiderDebug.log("[Wsyzy] progressive extra page fail src=" + src.label
                            + " page=" + page
                            + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
                    if (page == 1) {
                        if (firstPageFailed != null) firstPageFailed[0] = true;
                        abandon = true;
                    }
                }
            }
            return best;
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean typeOk(JSONObject vod, String wantType) {
        if (wantType == null || wantType.isEmpty()) return true;
        String cand = classifyType(vod.optString("type_name"));
        return cand.isEmpty() || cand.equals(wantType);
    }

    private static JSONObject pickBest(JSONArray list, String target, String year, String wantType) {
        if (list == null) return null;
        JSONObject best = null;
        int bestScore = -1;
        for (int j = 0; j < list.length(); j++) {
            JSONObject it = list.optJSONObject(j);
            if (it == null || !target.equals(normalize(it.optString("vod_name")))) continue;
            if (!typeOk(it, wantType)) continue;
            int score = 0;
            String candYear = it.optString("vod_year");
            if (!year.isEmpty() && !candYear.isEmpty()) score += year.equals(candYear) ? 10 : -10;
            if (score > bestScore) { bestScore = score; best = it; }
        }
        return best;
    }

    private static void addLines(List<String[]> out, JSONObject vod, String label) {
        List<String> fromOut = new ArrayList<>();
        List<String> urlOut = new ArrayList<>();
        splitPlayLines(vod.optString("vod_play_from"), vod.optString("vod_play_url"), fromOut, urlOut, label);
        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
    }

    // 与 Wsyzy.splitPlay 同口径：只保留直链（m3u8/mp4）组，副源组名加 [label] 前缀
    private static void splitPlayLines(String playFrom, String playUrl,
                                       List<String> fromOut, List<String> urlOut, String prefix) {
        if (playFrom == null || playUrl == null) return;
        String[] fromArr = playFrom.split("\\$\\$\\$");
        String[] urlArr = playUrl.split("\\$\\$\\$");
        int n = Math.min(fromArr.length, urlArr.length);
        for (int i = 0; i < n; i++) {
            String from = fromArr[i].trim();
            String episodes = urlArr[i].trim();
            if (from.isEmpty() || episodes.isEmpty()) continue;
            String[] epArr = episodes.split("#");
            boolean hasDirectEp = false;
            for (String ep : epArr) {
                String[] parts = ep.split("\\$");
                String url = parts.length > 1 ? parts[parts.length - 1] : parts[0];
                String lower = url.toLowerCase();
                if (lower.contains(".m3u8") || lower.contains(".mp4")) { hasDirectEp = true; break; }
            }
            if (!hasDirectEp) continue;
            fromOut.add(prefix == null ? from : "[" + prefix + "]" + from);
            urlOut.add(episodes);
        }
    }

    // 片名+年份+类型在 Wsyzy 主源候选里打分选最优。
    // 狂飙教训：精确条目在候选第 2 页，只查第 1 页时「包含+同年」凑够阈值选了同名电影。
    // 故：候选翻页查全（并行）、包含匹配不给年份分永不单独达标、类型不一致直接排除。
    private String[] matchWsyzy(String title, String year, String type) {
        List<String[]> candidates = new ArrayList<>(searchCandidates(title));
        String base = stripSeason(title);
        if (!base.equals(title)) candidates.addAll(searchCandidates(base));
        String target = normalize(title);
        String targetBase = normalize(base);
        String[] best = null;
        int bestScore = 0;
        for (String[] c : candidates) {
            String name = normalize(c[1]);
            int score;
            if (name.equals(target)) score = 100;
            else if (name.equals(targetBase) || stripSeasonNorm(name).equals(targetBase)) score = 80;
            else if (name.contains(targetBase) || targetBase.contains(name)) score = 40;
            else continue;
            String candType = c.length > 3 ? classifyType(c[3]) : "";
            if (!candType.isEmpty() && !type.isEmpty() && !candType.equals(type)) {
                SpiderDebug.log("[豆瓣] match reject type title=" + title + " want=" + type + " cand=" + c[1] + " typeName=" + c[3]);
                continue;
            }
            if (score >= 80 && !year.isEmpty() && !c[2].isEmpty()) score += year.equals(c[2]) ? 30 : -50;
            if (score > bestScore) { bestScore = score; best = c; }
        }
        SpiderDebug.log("[豆瓣] match candidates=" + candidates.size() + " bestScore=" + bestScore
                + (best == null ? "" : " best=" + best[1] + " year=" + best[2] + " typeName=" + (best.length > 3 ? best[3] : "")));
        return bestScore >= 70 ? best : null;
    }

    // 资源站 type_name -> movie/tv；判不准返回空（不排除）
    static String classifyType(String typeName) {
        if (typeName == null || typeName.isEmpty()) return "";
        if (typeName.contains("电影") || typeName.endsWith("片")) return "movie";
        if (typeName.contains("剧") || typeName.contains("综艺") || typeName.contains("动漫")
                || typeName.contains("动画") || typeName.contains("纪录") || typeName.contains("记录")) return "tv";
        return "";
    }

    private static String stripSeason(String title) {
        return title.replaceAll("\\s*第[一二三四五六七八九十0-9]+季\\s*$", "").trim();
    }

    private static String stripSeasonNorm(String norm) {
        return norm.replaceAll("第[一二三四五六七八九十0-9]+季$", "");
    }

    private JSONObject fetchMeta(String type, String dbId) {
        if (dbId == null || dbId.isEmpty()) return null;
        try {
            String url = siteUrl + "/" + ("tv".equals(type) ? "tv" : "movie") + "/" + dbId + apikey;
            JSONObject meta = new JSONObject(OkHttp.string(url, getHeader()));
            return meta.has("title") ? meta : null;
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] meta failed type=" + type + " id=" + dbId + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private String metaPic(JSONObject meta) {
        if (meta == null) return "";
        JSONObject pic = meta.optJSONObject("pic");
        String url = pic == null ? "" : pic.optString("large");
        if (url.isEmpty()) url = meta.optString("cover_url");
        return url.isEmpty() ? "" : url + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
    }

    private void applyMeta(Vod vod, JSONObject meta, boolean keepRemarks) {
        if (meta == null) return;
        vod.setVodArea(joinNames(meta.optJSONArray("countries")));
        vod.setVodDirector(joinNames(meta.optJSONArray("directors")));
        vod.setVodActor(joinNames(meta.optJSONArray("actors")));
        vod.setVodContent(meta.optString("intro"));
        if (!keepRemarks) {
            String rating = getRating(meta);
            if (!rating.isEmpty()) vod.setVodRemarks(rating + " · 资源站暂无此片");
        }
    }

    private void applyMetaJson(JSONObject vod, JSONObject meta, String title, String year) throws Exception {
        vod.put("vod_name", title);
        String pic = metaPic(meta);
        if (!pic.isEmpty()) vod.put("vod_pic", pic);
        if (!year.isEmpty()) vod.put("vod_year", year);
        String area = joinNames(meta.optJSONArray("countries"));
        if (!area.isEmpty()) vod.put("vod_area", area);
        String director = joinNames(meta.optJSONArray("directors"));
        if (!director.isEmpty()) vod.put("vod_director", director);
        String actor = joinNames(meta.optJSONArray("actors"));
        if (!actor.isEmpty()) vod.put("vod_actor", actor);
        String intro = meta.optString("intro");
        if (!intro.isEmpty()) vod.put("vod_content", intro);
        String rating = getRating(meta);
        if (!rating.isEmpty()) vod.put("vod_remarks", rating);
        JSONArray genres = meta.optJSONArray("genres");
        if (genres != null && genres.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < genres.length(); i++) { if (i > 0) sb.append(" "); sb.append(genres.optString(i)); }
            vod.put("type_name", sb.toString());
        }
    }

    private static String joinNames(JSONArray arr) {
        if (arr == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            Object o = arr.opt(i);
            String name = o instanceof JSONObject ? ((JSONObject) o).optString("name") : String.valueOf(o);
            if (name == null || name.isEmpty() || "null".equals(name)) continue;
            if (sb.length() > 0) sb.append(" ");
            sb.append(name);
            if (sb.length() > 120) break;
        }
        return sb.toString();
    }

    private String makeId(String type, String dbId, String title, String year) {
        try {
            return "db:" + type + ":" + dbId + ":" + URLEncoder.encode(title, "UTF-8") + ":" + (year == null ? "" : year);
        } catch (Exception e) {
            return "msearch:" + dbId;
        }
    }

    private List<Vod> parseVodListFromJSONArray(JSONArray items) {
        List<Vod> list = new ArrayList<>();
        if (items == null) return list;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String type = item.optString("type");
            if (!"movie".equals(type) && !"tv".equals(type)) continue; // 跳过片单/广告
            String name = item.optString("title");
            if (name.isEmpty()) continue;
            String year = item.optString("year");
            if (year.isEmpty()) year = parseYear(item.optString("card_subtitle"));
            String remark = getRating(item);
            if (!year.isEmpty()) remark = remark.isEmpty() ? year : remark + " · " + year;
            Vod vod = new Vod(makeId(type, item.optString("id"), name, year), name, getPic(item), remark);
            vod.setVodYear(year);
            list.add(vod);
        }
        return list;
    }

    private static String parseYear(String subtitle) {
        if (subtitle == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(subtitle);
        return m.find() ? m.group() : "";
    }

    private String getRating(JSONObject item) {
        try {
            JSONObject rating = item.optJSONObject("rating");
            if (rating == null) return "";
            double value = rating.optDouble("value", 0);
            return value > 0 ? "评分：" + rating.optString("value") : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String getPic(JSONObject item) {
        try {
            JSONObject pic = item.optJSONObject("pic");
            String url = pic == null ? "" : pic.optString("normal");
            if (url.isEmpty()) url = item.optString("cover_url");
            return url.isEmpty() ? "" : url + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
        } catch (Exception e) {
            return "";
        }
    }

    private String getTags(HashMap<String, String> extend) {
        StringBuilder tags = new StringBuilder();
        for (Map.Entry<String, String> e : extend.entrySet()) {
            if ("sort".equals(e.getKey())) continue;
            String v = e.getValue();
            if (v == null || v.isEmpty() || "全部".equals(v)) continue;
            if (tags.length() > 0) tags.append(",");
            tags.append(v);
        }
        return tags.toString();
    }

    // 筛选定义写死（原靠 ext 外部 JSON 且配置未配，筛选是坏的）；枚举取自豆瓣 filter_tags 官方口径并实测
    private LinkedHashMap<String, List<Filter>> buildFilters() {
        LinkedHashMap<String, List<Filter>> filters = new LinkedHashMap<>();
        filters.put("hot_gaia", Arrays.asList(
                new Filter("sort", "排序", values(new String[][]{{"推荐", "recommend"}, {"时间", "time"}, {"评分", "rank"}})),
                new Filter("area", "地区", values(new String[][]{{"全部", "全部"}, {"中国大陆", "中国大陆"}, {"美国", "美国"}, {"日本", "日本"}, {"韩国", "韩国"}, {"英国", "英国"}, {"法国", "法国"}, {"印度", "印度"}, {"泰国", "泰国"}}))));
        filters.put("tv_hot", Arrays.asList(
                new Filter("type", "类型", values(new String[][]{{"热播", "tv_hot"}, {"国产剧", "tv_domestic"}, {"美剧", "tv_american"}, {"日剧", "tv_japanese"}, {"韩剧", "tv_korean"}, {"动画", "tv_animation"}}))));
        filters.put("movie", recommendFilters(true));
        filters.put("tv", recommendFilters(false));
        filters.put("rank_list_movie", Arrays.asList(
                new Filter("榜单", "榜单", values(new String[][]{{"实时热门", "movie_real_time_hotest"}, {"Top250", "movie_top250"}}))));
        filters.put("rank_list_tv", Arrays.asList(
                new Filter("榜单", "榜单", values(new String[][]{{"实时热门", "tv_real_time_hotest"}}))));
        return filters;
    }

    private List<Filter> recommendFilters(boolean movie) {
        List<Filter> list = new ArrayList<>();
        list.add(new Filter("sort", "排序", values(new String[][]{{"综合", "T"}, {"近期热度", "U"}, {"首映时间", "R"}, {"高分优先", "S"}})));
        list.add(new Filter("类型", "类型", values(new String[][]{{"全部", "全部"}, {"剧情", "剧情"}, {"喜剧", "喜剧"}, {"动作", "动作"}, {"爱情", "爱情"}, {"科幻", "科幻"}, {"动画", "动画"}, {"悬疑", "悬疑"}, {"惊悚", "惊悚"}, {"恐怖", "恐怖"}, {"犯罪", "犯罪"}, {"古装", "古装"}})));
        list.add(new Filter("地区", "地区", values(new String[][]{{"全部", "全部"}, {"中国大陆", "中国大陆"}, {"美国", "美国"}, {"日本", "日本"}, {"韩国", "韩国"}, {"英国", "英国"}, {"法国", "法国"}, {"印度", "印度"}, {"泰国", "泰国"}, {"中国香港", "中国香港"}, {"中国台湾", "中国台湾"}})));
        list.add(new Filter("年代", "年代", values(new String[][]{{"全部", "全部"}, {"2026", "2026"}, {"2025", "2025"}, {"2024", "2024"}, {"2023", "2023"}, {"2022", "2022"}, {"2021", "2021"}, {"2020", "2020"}, {"2020年代", "2020年代"}, {"2010年代", "2010年代"}, {"2000年代", "2000年代"}, {"90年代", "90年代"}})));
        if (!movie) list.add(new Filter("平台", "平台", values(new String[][]{{"全部", "全部"}, {"腾讯视频", "腾讯视频"}, {"爱奇艺", "爱奇艺"}, {"优酷", "优酷"}, {"湖南卫视", "湖南卫视"}, {"Netflix", "Netflix"}, {"HBO", "HBO"}, {"BBC", "BBC"}, {"NHK", "NHK"}, {"tvN", "tvN"}})));
        return list;
    }

    private List<Filter.Value> values(String[][] pairs) {
        List<Filter.Value> list = new ArrayList<>();
        for (String[] p : pairs) list.add(new Filter.Value(p[0], p[1]));
        return list;
    }

    // 自带归一化（不改 Wsyzy.java）：去空格/标点、剥尾部括号、季数中文数字转阿拉伯
    static String normalize(String name) {
        if (name == null) return "";
        String s = name.trim().replaceAll("[\\s　]+", "");
        s = s.replaceAll("[（(][^（）()]*[）)]$", "");
        s = s.replaceAll("[·・:：,，.。!！?？'\"“”‘’\\-—_~～/\\\\|]+", "");
        String[] cn = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        for (int i = 0; i < cn.length; i++) s = s.replace("第" + cn[i] + "季", "第" + (i + 1) + "季");
        return s.toLowerCase();
    }

    // 自带候选搜索（与 Wsyzy 主源同一接口，videolist 带年份/类型）；详情/播放仍委托 Wsyzy 原有逻辑。
    // 第 1、2 页并行查（精确条目常被短剧挤到第 2 页），总页数更多且无精确命中时再补第 3 页。
    private List<String[]> searchCandidates(String title) {
        List<String[]> out = new ArrayList<>();
        try {
            String wd = URLEncoder.encode(title, "UTF-8");
            String base = "http://caiji.jjzyapi.com/api.php/provide/vod?ac=videolist&wd=" + wd;
            ExecutorService pool = Executors.newFixedThreadPool(2);
            Future<JSONObject> f1 = pool.submit((Callable<JSONObject>) () -> new JSONObject(OkHttp.string(base)));
            Future<JSONObject> f2 = pool.submit((Callable<JSONObject>) () -> new JSONObject(OkHttp.string(base + "&pg=2")));
            JSONObject root = null;
            try { root = f1.get(12, TimeUnit.SECONDS); } catch (Throwable e) {
                SpiderDebug.log("[豆瓣] match candidates pg1 failed title=" + title + " err=" + e.getClass().getSimpleName());
            }
            int pagecount = root == null ? 1 : root.optInt("pagecount", 1);
            addCandidates(out, root);
            if (pagecount >= 2) {
                try { addCandidates(out, f2.get(12, TimeUnit.SECONDS)); } catch (Throwable e) {
                    SpiderDebug.log("[豆瓣] match candidates pg2 failed title=" + title + " err=" + e.getClass().getSimpleName());
                }
            }
            pool.shutdownNow();
            String target = normalize(title);
            boolean exact = false;
            for (String[] c : out) if (normalize(c[1]).equals(target)) { exact = true; break; }
            if (!exact && pagecount >= 3) {
                addCandidates(out, new JSONObject(OkHttp.string(base + "&pg=3")));
            }
        } catch (Throwable e) {
            SpiderDebug.log("[豆瓣] match candidates failed title=" + title + " err=" + e.getMessage());
        }
        if (out.isEmpty()) {
            try {
                String wd = URLEncoder.encode(title, "UTF-8");
                JSONObject root = new JSONObject(OkHttp.string("https://caiji.jjzyapi.com/index.php/ajax/suggest.html?mid=1&wd=" + wd));
                JSONArray list = root.optJSONArray("list");
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject it = list.getJSONObject(i);
                        out.add(new String[]{it.optString("id"), it.optString("name"), "", ""});
                    }
                }
            } catch (Throwable e) {
                SpiderDebug.log("[豆瓣] match suggest failed title=" + title + " err=" + e.getMessage());
            }
        }
        return out;
    }

    private static void addCandidates(List<String[]> out, JSONObject root) {
        if (root == null) return;
        JSONArray list = root.optJSONArray("list");
        if (list == null) return;
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it == null) continue;
            out.add(new String[]{it.optString("vod_id"), it.optString("vod_name"),
                    it.optString("vod_year"), it.optString("type_name")});
        }
    }
}
