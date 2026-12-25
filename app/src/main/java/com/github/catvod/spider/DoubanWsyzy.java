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

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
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
        // 纯数字 id（Wsyzy 降级搜索结果）直接走 Wsyzy 详情
        if (id.matches("\\d+")) return wsyzy.detailContent(ids);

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
        ExecutorService pool = Executors.newFixedThreadPool(2);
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
        pool.shutdownNow();
        if (title.isEmpty()) {
            SpiderDebug.log("[豆瓣] detail no title id=" + id);
            return Result.error("豆瓣条目信息缺失，无法匹配资源");
        }
        String matchName = "", matchYear = "", matchType = "";
        if (matchId == null && best != null) {
            matchId = best[0]; matchName = best[1]; matchYear = best[2]; matchType = best.length > 3 ? best[3] : "";
            MATCH_CACHE.put(cacheKey, matchId);
        }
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
        if (cached != null && System.currentTimeMillis() - Long.parseLong(cached[0]) < 180000) {
            SpiderDebug.log("[豆瓣] detail cache hit id=" + matchId + " cost=" + (System.currentTimeMillis() - t0) + "ms");
            return cached[1];
        }
        String detail = wsyzy.detailContent(Arrays.asList(matchId));
        String result = detail;
        if (meta != null) {
            try {
                JSONObject root = new JSONObject(detail);
                JSONArray list = root.optJSONArray("list");
                if (list != null && list.length() > 0) {
                    JSONObject vod = list.getJSONObject(0);
                    applyMetaJson(vod, meta, title, year);
                    result = root.toString();
                }
            } catch (Throwable e) {
                SpiderDebug.log("[豆瓣] detail meta overlay failed: " + e.getMessage());
            }
        }
        if (result != null && result.contains("vod_play_url")) {
            DETAIL_CACHE.put(matchId, new String[]{String.valueOf(System.currentTimeMillis()), result});
        }
        SpiderDebug.log("[豆瓣] detail done id=" + matchId + " cost=" + (System.currentTimeMillis() - t0) + "ms");
        return result;
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return wsyzy.playerContent(flag, id, vipFlags);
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
