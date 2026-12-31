package com.github.catvod.spider;

import android.text.TextUtils;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 爱陆剧 iluju（www.iluju.com）—— 纯 JSON API 版
 * -------------------------------------------------------------------------
 * 站点：Vite + React SPA，数据全走同源 /api/*，无需鉴权（仅播放解析需 session token）。
 *
 * 【实采 API】
 *   GET /api/bootstrap?lang=zh              站点配置、热搜
 *   GET /api/discover?lang=zh&category=...&genre=&region=&year=&platform=&sort=&page=&pageSize=
 *                                           分类/筛选/分页：{items, total, page, pageSize, facets}
 *   GET /api/title/{type}/{id}?lang=zh       详情：{..., seasons:[{seasonNumber, episodes:[...]}]}
 *   GET /api/search?q=关键词&lang=zh          搜索：{items, total, suggestions}
 *   POST /api/play/session  {"titleId":id}   → {token, expiresAt, ttlSeconds}
 *   POST /api/play/match    {"titleId":id}   (Header X-Play-Token)
 *                                            → {seasons:[{season, workId, lines:[{id,label,episodeList}]}], workProof}
 *   GET /api/play/resolve?titleId=&type=&lineId=&season=&episode=&workId=&lang=
 *                                            (Header X-Play-Token) → {ok, data:{url, format, lineLabel}}
 *
 * 【播放链路】session → match → resolve；实测 resolve 仅需 X-Play-Token 一个头。
 * 【字段】title/posterUrl 等本地化为 {hans, hant} 对象；posterUrl 是 /img/tmdb/... 相对路径，需拼站点根。
 * 【定制】首页无推荐；国产剧排第一（drama + region=cn，编码 "drama_cn"）；过滤成人内容。
 */
public class Iluju extends Spider {

    private static final String BASE = "https://www.iluju.com";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int PAGE_SIZE = 24;

    /** 分类表：{tid, 显示名, 固定region(空=不锁)} */
    private static final String[][] CATES = {
            {"drama_cn", "国产剧", "cn"},
            {"drama", "剧集", ""},
            {"movie", "电影", ""},
            {"anime", "动漫", ""},
    };

    /** 广告/成人过滤 */
    private static final String[] ADULT_WORDS = {
            "同性", "耽美", "情色", "色情", "三级", "成人", "福利片", "裸", "淫", "艳照", "春宫"
    };

    private static final Map<String, String> HEADERS = new HashMap<>();

    // ==================== 缓存（详情提速） ====================

    /** token 缓存：按 titleId，过期取 ttlSeconds 的 80%，无 ttl 时保守 300 秒 */
    private static final ConcurrentHashMap<String, TokenEntry> TOKEN_CACHE = new ConcurrentHashMap<>();
    /** 详情结果缓存：按完整 id，10 分钟，限 50 条 */
    private static final ConcurrentHashMap<String, DetailEntry> DETAIL_CACHE = new ConcurrentHashMap<>();
    private static final long DETAIL_TTL_MS = 10 * 60 * 1000L;
    private static final int DETAIL_CACHE_MAX = 50;
    private static final long FACETS_TTL_MS = 6 * 60 * 60 * 1000L;
    private static volatile JSONObject facetsCache;
    private static volatile long facetsCacheAt;

    private static class TokenEntry {
        final String token;
        final long expireAt;

        TokenEntry(String token, long expireAt) {
            this.token = token;
            this.expireAt = expireAt;
        }
    }

    private static class DetailEntry {
        final String result;
        final long expireAt;

        DetailEntry(String result, long expireAt) {
            this.result = result;
            this.expireAt = expireAt;
        }
    }

    private static class TokenResult {
        final String token;
        final boolean cacheHit;

        TokenResult(String token, boolean cacheHit) {
            this.token = token;
            this.cacheHit = cacheHit;
        }
    }

    /**
     * 取 play token：优先缓存，force 时强制刷新。
     * 详情与播放共用；调用方在 match/resolve 失败且 cacheHit 时 force 重试一次。
     */
    private static TokenResult getToken(String titleId, boolean force) {
        long start = System.currentTimeMillis();
        if (!force) {
            TokenEntry e = TOKEN_CACHE.get(titleId);
            if (e != null && e.expireAt > start) {
                log("session cost=" + (System.currentTimeMillis() - start) + "ms cache=hit");
                return new TokenResult(e.token, true);
            }
        }
        JSONObject sess = null;
        try {
            sess = postJson("/api/play/session", new JSONObject().put("titleId", titleId).toString(), null);
        } catch (Exception ex) {
            log("session 异常 " + ex.getMessage());
        }
        String token = sess == null ? "" : sess.optString("token", "");
        if (!TextUtils.isEmpty(token)) {
            long ttl = sess.optLong("ttlSeconds", 0);
            if (ttl <= 0) ttl = 300; // 无 ttl 时保守 300 秒
            if (TOKEN_CACHE.size() >= DETAIL_CACHE_MAX) TOKEN_CACHE.clear();
            TOKEN_CACHE.put(titleId, new TokenEntry(token, System.currentTimeMillis() + ttl * 800L));
        } else {
            TOKEN_CACHE.remove(titleId);
        }
        log("session cost=" + (System.currentTimeMillis() - start) + "ms cache=miss");
        return new TokenResult(token, false);
    }

    static {
        HEADERS.put("User-Agent", UA);
        HEADERS.put("Accept", "application/json");
        HEADERS.put("Referer", BASE + "/");
    }

    // ==================== 基础设施 ====================

    private static String enc(String s) {
        if (TextUtils.isEmpty(s)) return "";
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String log(String s) {
        try {
            SpiderDebug.log("[爱陆剧] " + s);
        } catch (Exception ignored) {
        }
        return s;
    }

    private static String get(String path, Map<String, String> hdr) {
        Map<String, String> h = new HashMap<>(HEADERS);
        if (hdr != null) h.putAll(hdr);
        return OkHttp.string(BASE + path, h);
    }

    private static JSONObject getJson(String path, Map<String, String> hdr) {
        try {
            String raw = get(path, hdr);
            if (TextUtils.isEmpty(raw)) return null;
            return new JSONObject(raw);
        } catch (Exception e) {
            log("GET " + path + " 异常 " + e.getMessage());
            return null;
        }
    }

    private static JSONObject postJson(String path, String json, Map<String, String> hdr) {
        try {
            Map<String, String> h = new HashMap<>(HEADERS);
            h.put("Content-Type", "application/json");
            if (hdr != null) h.putAll(hdr);
            OkResult r = OkHttp.post(BASE + path, json, h);
            String body = r.getBody();
            if (TextUtils.isEmpty(body)) return null;
            return new JSONObject(body);
        } catch (Exception e) {
            log("POST " + path + " 异常 " + e.getMessage());
            return null;
        }
    }

    /** 本地化字段 {hans,hant} → 简体字符串 */
    private static String hans(JSONObject o, String key) {
        if (o == null) return "";
        JSONObject v = o.optJSONObject(key);
        if (v != null) {
            String s = v.optString("hans", "");
            if (!s.isEmpty()) return s;
            return v.optString("hant", "");
        }
        return o.optString(key, "");
    }

    /** 相对图片路径 → 完整 URL */
    private static String img(String u) {
        if (TextUtils.isEmpty(u)) return "";
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        if (u.startsWith("/")) return BASE + u;
        return BASE + "/" + u;
    }

    private static boolean adult(String name) {
        for (String w : ADULT_WORDS) if (name.contains(w)) return true;
        return false;
    }

    // ==================== 筛选（facets 动态生成） ====================

    private JSONObject facets() {
        long now = System.currentTimeMillis();
        if (facetsCache != null && now - facetsCacheAt < FACETS_TTL_MS) {
            log("facets cache=hit");
            return facetsCache;
        }
        long start = now;
        JSONObject j = getJson("/api/discover?lang=zh&category=drama", null);
        JSONObject f = j == null ? null : j.optJSONObject("facets");
        if (f != null) {
            facetsCache = f;
            facetsCacheAt = System.currentTimeMillis();
        }
        log("facets cost=" + (System.currentTimeMillis() - start) + "ms cache=miss");
        return f != null ? f : facetsCache;
    }

    /** 选项列表 → String[][] {{n,v},...} */
    private static String[][] fromArr(JSONArray arr, String nameKey, String valKey) {
        List<String[]> vs = new ArrayList<>();
        vs.add(new String[]{"全部", ""});
        if (arr == null) return vs.toArray(new String[0][0]);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String n = (nameKey == null) ? String.valueOf(o.optInt(valKey))
                    : (o.optJSONObject(nameKey) != null ? hans(o, nameKey) : o.optString(nameKey));
            String v = String.valueOf(o.optString(valKey, o.optString("code", "")));
            if (n.isEmpty() || v.isEmpty()) continue;
            vs.add(new String[]{n, v});
        }
        return vs.toArray(new String[0][0]);
    }

    /** 拼一个筛选项 JSON 对象：{"key":...,"name":...,"value":[{"n":...,"v":...}]} */
    private static String dimJson(String key, String name, String[][] vs) {
        StringBuilder sb = new StringBuilder("{\"key\":\"").append(key)
                .append("\",\"name\":\"").append(name).append("\",\"value\":[");
        for (int i = 0; i < vs.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"n\":\"").append(esc(vs[i][0])).append("\",\"v\":\"").append(esc(vs[i][1])).append("\"}");
        }
        return sb.append("]}").toString();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private String buildFilters() {
        JSONObject f = facets();
        String[][] genres = fromArr(f == null ? null : f.optJSONArray("genres"), "name", "id");
        String[][] regions = fromArr(f == null ? null : f.optJSONArray("regions"), "name", "code");
        String[][] years = fromArr(f == null ? null : f.optJSONArray("years"), null, "0");
        String[][] platforms = fromArr(f == null ? null : f.optJSONArray("platforms"), "name", "slug");
        String[][] sorts = {{"热播优先", "hot"}, {"高分口碑", "rating"}, {"最新上线", "newest"}};
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < CATES.length; i++) {
            if (i > 0) sb.append(',');
            String[] c = CATES[i];
            sb.append('"').append(c[0]).append("\":[");
            sb.append(dimJson("genre", "类型", genres)).append(',');
            if (c[2].isEmpty()) sb.append(dimJson("region", "地区", regions)).append(',');
            sb.append(dimJson("year", "年份", years)).append(',');
            sb.append(dimJson("platform", "平台", platforms)).append(',');
            sb.append(dimJson("sort", "排序", sorts));
            sb.append(']');
        }
        return sb.append('}').toString();
    }

    // ==================== 首页（无推荐） ====================

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONArray classes = new JSONArray();
        for (String[] c : CATES) {
            classes.put(new JSONObject().put("type_id", c[0]).put("type_name", c[1]));
        }
        StringBuilder sb = new StringBuilder("{\"class\":").append(classes.toString());
        if (filter) sb.append(",\"filters\":").append(buildFilters());
        sb.append(",\"list\":[]}");
        log("homeContent 仅分类，无推荐流");
        return sb.toString();
    }

    // ==================== 列表 ====================

    private Vod item(JSONObject o) {
        Vod v = new Vod();
        v.setVodId(o.optString("id"));
        v.setVodName(hans(o, "title"));
        v.setVodPic(img(o.optString("posterUrl")));
        v.setVodYear(String.valueOf(o.optInt("year")));
        String area = o.optString("region", "");
        if ("cn".equals(area)) area = "中国大陆";
        else if ("hk".equals(area)) area = "中国香港";
        else if ("tw".equals(area)) area = "中国台湾";
        v.setVodArea(area);
        StringBuilder actors = new StringBuilder();
        JSONArray cast = o.optJSONArray("cast");
        if (cast != null) {
            for (int i = 0; i < cast.length(); i++) {
                if (i > 0) actors.append(",");
                actors.append(cast.optString(i));
            }
        }
        v.setVodActor(actors.toString());
        v.setVodContent(hans(o, "overview"));
        StringBuilder tags = new StringBuilder();
        JSONArray gs = o.optJSONArray("genres");
        if (gs != null) {
            for (int i = 0; i < gs.length(); i++) tags.append(hans(gs.optJSONObject(i), "name")).append(" ");
        }
        if (!o.optString("qualityTag", "").isEmpty()) tags.append(o.optString("qualityTag"));
        v.setVodTag(tags.toString().trim());
        StringBuilder remark = new StringBuilder();
        if (o.optBoolean("playable")) {
            if (!o.optString("qualityTag", "").isEmpty()) remark.append(o.optString("qualityTag")).append(" ");
            if (o.optInt("currentEpisode", 0) > 0 && o.optInt("episodeCount", 0) > 0)
                remark.append("更新至").append(o.optInt("currentEpisode")).append("/").append(o.optInt("episodeCount"));
            else if (o.optInt("episodeCount", 0) > 0)
                remark.append("全").append(o.optInt("episodeCount")).append("集");
        }
        v.setVodRemarks(remark.toString().trim());
        return v;
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        int page = 1;
        try {
            page = Integer.parseInt(pg);
        } catch (Exception ignored) {
        }
        String t = tid == null ? "drama" : tid;
        String region = "";
        if (t.contains("_")) {
            region = t.substring(t.indexOf('_') + 1);
            t = t.substring(0, t.indexOf('_'));
        }
        StringBuilder q = new StringBuilder("/api/discover?lang=zh&category=").append(enc(t));
        if (!region.isEmpty()) q.append("&region=").append(enc(region));
        else if (!TextUtils.isEmpty(pick(extend, "region"))) q.append("&region=").append(enc(pick(extend, "region")));
        if (!TextUtils.isEmpty(pick(extend, "genre"))) q.append("&genre=").append(enc(pick(extend, "genre")));
        if (!TextUtils.isEmpty(pick(extend, "year"))) q.append("&year=").append(enc(pick(extend, "year")));
        if (!TextUtils.isEmpty(pick(extend, "platform"))) q.append("&platform=").append(enc(pick(extend, "platform")));
        q.append("&sort=").append(enc(pick(extend, "sort", "hot")));
        q.append("&page=").append(page).append("&pageSize=").append(PAGE_SIZE);

        JSONObject j = getJson(q.toString(), null);
        List<Vod> vods = new ArrayList<>();
        int total = 0, totalPages = page;
        if (j != null) {
            total = j.optInt("total");
            totalPages = j.optInt("totalPages", page);
            JSONArray arr = j.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null || adult(hans(o, "title"))) continue;
                    vods.add(item(o));
                }
            }
        }
        log("category tid=" + tid + " pg=" + page + " → " + vods.size() + "/" + total);
        return Result.get().vod(vods).page(page, totalPages, PAGE_SIZE, total).string();
    }

    // ==================== 搜索 ====================

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        JSONObject j = getJson("/api/search?lang=zh&q=" + enc(key), null);
        // 搜索出口过滤：标题必须原样包含搜索词（字面严格）
        List<Vod> vods = new ArrayList<>();
        if (j != null) {
            JSONArray arr = j.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null || adult(hans(o, "title")) || key == null || !hans(o, "title").contains(key)) continue;
                    vods.add(item(o));
                }
            }
        }
        log("search key=" + key + " → " + vods.size());
        return Result.get().vod(vods).string();
    }

    // ==================== 详情 ====================

    @Override
    public String detailContent(List<String> ids) throws Exception {
        if (ids == null || ids.isEmpty()) return Result.error("缺少视频ID");
        String id = ids.get(0); // 形如 "tv-95842" 或 "movie-123"
        long totalStart = System.currentTimeMillis();
        DetailEntry cached = DETAIL_CACHE.get(id);
        if (cached != null && cached.expireAt > totalStart) {
            log("detail id=" + id + " total cost=" + (System.currentTimeMillis() - totalStart) + "ms cache=hit");
            return cached.result;
        }
        int slash = id.indexOf('/');
        String type = slash > 0 ? id.substring(0, slash) : (id.startsWith("movie") ? "movie" : "tv");
        final String titleId = slash > 0 ? id.substring(slash + 1) : id;

        // title 与 session 互不依赖，并行：title 走线程池，session 在调用线程
        final AtomicReference<JSONObject> tdRef = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        Init.execute(() -> {
            long start = System.currentTimeMillis();
            try {
                tdRef.set(getJson("/api/title/" + enc(type) + "/" + enc(titleId) + "?lang=zh", null));
            } catch (Exception e) {
                log("title 异常 " + e.getMessage());
            } finally {
                log("title cost=" + (System.currentTimeMillis() - start) + "ms cache=miss");
                latch.countDown();
            }
        });
        TokenResult tokenResult = getToken(titleId, false);
        try {
            latch.await(35, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        JSONObject td = tdRef.get();
        Vod vod = new Vod();
        vod.setVodId(id);
        if (td == null && TextUtils.isEmpty(tokenResult.token)) {
            log("detail id=" + id + " total cost=" + (System.currentTimeMillis() - totalStart) + "ms cache=miss");
            return Result.get().vod(vod).string();
        }
        if (td == null) td = new JSONObject();
        vod.setVodName(hans(td, "title"));
        vod.setVodPic(img(td.optString("posterUrl")));
        vod.setVodYear(String.valueOf(td.optInt("year")));
        vod.setVodContent(hans(td, "overview"));
        StringBuilder actors = new StringBuilder();
        JSONArray cast = td.optJSONArray("cast");
        if (cast != null) {
            for (int i = 0; i < cast.length(); i++) {
                if (i > 0) actors.append(",");
                actors.append(cast.optString(i));
            }
        }
        vod.setVodActor(actors.toString());
        JSONArray dir = td.optJSONArray("director");
        if (dir != null && dir.length() > 0) vod.setVodDirector(dir.optString(0));

        // match 拿真实线路与分集（token 已与 title 并行取得/缓存）
        if (TextUtils.isEmpty(tokenResult.token)) {
            log("detail 无 play token titleId=" + titleId + " total cost=" + (System.currentTimeMillis() - totalStart) + "ms cache=miss");
            return Result.get().vod(vod).string();
        }
        JSONObject match = fetchMatch(titleId, tokenResult.token);
        if ((match == null || match.optJSONArray("seasons") == null) && tokenResult.cacheHit) {
            // 缓存 token 可能已失效，强制刷新重试一次
            tokenResult = getToken(titleId, true);
            if (!TextUtils.isEmpty(tokenResult.token)) match = fetchMatch(titleId, tokenResult.token);
        }
        if (match == null) {
            log("detail id=" + id + " match 失败 total cost=" + (System.currentTimeMillis() - totalStart) + "ms cache=miss");
            return Result.get().vod(vod).string();
        }

        List<String> froms = new ArrayList<>();
        List<String> urlGroups = new ArrayList<>();
        JSONArray seasons = match.optJSONArray("seasons");
        if (seasons != null) {
            for (int s = 0; s < seasons.length(); s++) {
                JSONObject se = seasons.optJSONObject(s);
                if (se == null || !se.optBoolean("playable", true)) continue;
                String season = String.valueOf(se.optInt("season"));
                String workId = se.optString("workId", "");
                JSONArray lines = se.optJSONArray("lines");
                if (lines == null) continue;
                for (int l = 0; l < lines.length(); l++) {
                    JSONObject ln = lines.optJSONObject(l);
                    if (ln == null) continue;
                    String lineId = ln.optString("id", "");
                    String lineName = hans(ln.optJSONObject("label"), "hans");
                    if (lineName.isEmpty()) lineName = "线路" + (l + 1);
                    if (seasons.length() > 1) lineName = "S" + season + " " + lineName;
                    JSONArray eps = ln.optJSONArray("episodeList");
                    int epCount = ln.optInt("episodeCount", se.optInt("episodes", 0));
                    List<String> one = new ArrayList<>();
                    if (eps != null && eps.length() > 0) {
                        // 第三方线路：用服务端给的 episodeList
                        for (int e = 0; e < eps.length(); e++) {
                            JSONObject ep = eps.optJSONObject(e);
                            if (ep == null) continue;
                            String epName = ep.optString("name", "第" + (e + 1) + "集");
                            String playId = titleId + "|" + type + "|" + lineId + "|" + season + "|" + (e + 1) + "|" + workId;
                            one.add(epName + "$" + playId);
                        }
                    } else if (epCount > 0) {
                        // 官线 official:*：服务端不下发 episodeList，按 episodeCount 生成选集
                        // （实测 resolve 传 episode=1..epCount 均能拿到对应集真地址）
                        for (int e = 1; e <= epCount; e++) {
                            String playId = titleId + "|" + type + "|" + lineId + "|" + season + "|" + e + "|" + workId;
                            one.add("第" + e + "集$" + playId);
                        }
                    }
                    if (!one.isEmpty()) {
                        froms.add(lineName);
                        urlGroups.add(join(one, "#"));
                    }
                }
            }
        }
        if (!froms.isEmpty()) {
            vod.setVodPlayFrom(join(froms, "$$$"));
            vod.setVodPlayUrl(join(urlGroups, "$$$"));
        }
        String result = Result.get().vod(vod).string();
        if (!froms.isEmpty()) {
            if (DETAIL_CACHE.size() >= DETAIL_CACHE_MAX) DETAIL_CACHE.clear();
            DETAIL_CACHE.put(id, new DetailEntry(result, System.currentTimeMillis() + DETAIL_TTL_MS));
        }
        log("detail id=" + id + " 线路=" + froms.size() + " total cost=" + (System.currentTimeMillis() - totalStart) + "ms cache=miss");
        return result;
    }

    private JSONObject fetchMatch(String titleId, String token) {
        long start = System.currentTimeMillis();
        Map<String, String> th = new HashMap<>();
        th.put("X-Play-Token", token);
        JSONObject match = null;
        try {
            match = postJson("/api/play/match", new JSONObject().put("titleId", titleId).toString(), th);
        } catch (Exception e) {
            log("match 异常 " + e.getMessage());
        }
        log("match cost=" + (System.currentTimeMillis() - start) + "ms cache=miss");
        return match;
    }

    // ==================== 播放 ====================

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        if (TextUtils.isEmpty(id)) return Result.error("播放地址为空");
        String[] p = id.split("\\|");
        if (p.length < 6) return Result.error("播放信息不完整");
        String titleId = p[0], type = p[1], lineId = p[2], season = p[3], episode = p[4], workId = p[5];

        // token 与详情共用缓存；resolve 失败且命中缓存时强制刷新重试一次
        TokenResult tokenResult = getToken(titleId, false);
        if (TextUtils.isEmpty(tokenResult.token)) return Result.error("获取播放凭证失败");
        String url = resolveUrl(titleId, type, lineId, season, episode, workId, tokenResult.token);
        if (TextUtils.isEmpty(url) && tokenResult.cacheHit) {
            tokenResult = getToken(titleId, true);
            if (!TextUtils.isEmpty(tokenResult.token))
                url = resolveUrl(titleId, type, lineId, season, episode, workId, tokenResult.token);
        }
        log("player " + id + " -> " + url);
        if (TextUtils.isEmpty(url)) return Result.error("解析播放地址失败");
        Result res = Result.get().url(url);
        if (url.contains("m3u8")) res.m3u8();
        return res.string();
    }

    private String resolveUrl(String titleId, String type, String lineId, String season,
                              String episode, String workId, String token) {
        long start = System.currentTimeMillis();
        StringBuilder q = new StringBuilder("/api/play/resolve?lang=zh");
        q.append("&titleId=").append(enc(titleId));
        q.append("&type=").append(enc(type));
        q.append("&lineId=").append(enc(lineId));
        q.append("&season=").append(enc(season));
        q.append("&episode=").append(enc(episode));
        if (!TextUtils.isEmpty(workId)) q.append("&workId=").append(enc(workId));
        Map<String, String> h = new HashMap<>();
        h.put("X-Play-Token", token);
        JSONObject r = getJson(q.toString(), h);
        String url = "";
        if (r != null) {
            JSONObject d = r.optJSONObject("data");
            if (d != null) url = d.optString("url", "");
        }
        log("resolve cost=" + (System.currentTimeMillis() - start) + "ms cache=miss");
        return url;
    }

    // ==================== 工具 ====================

    private static String pick(HashMap<String, String> m, String k) {
        return pick(m, k, "");
    }

    private static String pick(HashMap<String, String> m, String k, String def) {
        if (m == null) return def;
        String v = m.get(k);
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
