package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class Wsyzy extends Spider {

    // ========================================================
    // ==================== 配置区 开始 =======================
    // ========================================================

    // 主接口：负责分类 + 列表 + 详情主线路
    private static final String MAIN_API = "http://caiji.jjzyapi.com/api.php/provide/vod";

    // 主接口 suggest 搜索（优先使用）
    private static final String SEARCH_API = "https://caiji.jjzyapi.com/index.php/ajax/suggest.html?mid=1";

    // 副接口列表：要加新源只需在这里追加一行
    // SearchMode.PROVIDE_VOD     → ?ac=videolist&wd=  （标准苹果CMS采集接口，baseUrl需填完整接口地址，可带 /from/xxx 指定线路）
    // SearchMode.SUGGEST         → /index.php/ajax/suggest.html?mid=1&wd=  （suggest接口精确匹配id，baseUrl只填根域名；
    //                                如需指定采集线路，detailPath 传 "/from/xxx"，会拼在详情接口路径后面）
    // SearchMode.APIJSON_DETAIL  → ?wd=xxx&ac=detail  （搜索详情合一接口，一次请求直接返回匹配详情，baseUrl填完整接口地址）
    private static final ExtraSource[] SOURCES = {
            new ExtraSource("备芒果", "https://caiji.mgzyapi.com/api.php/provide/vod",                SearchMode.PROVIDE_VOD),
            new ExtraSource("备巨浪", "https://api.juliang.live/api/provide/vod",                SearchMode.PROVIDE_VOD),
            new ExtraSource("备电影天堂", "https://api.dyttcj.com/api.php/provide/vod/from/dyttm3u8", SearchMode.PROVIDE_VOD), // suggest 前20无精确条目（如狂飙），videolist/detail 可命中
            new ExtraSource("备1080资源", "https://api.yyzy-tv.vip/inc/apijson.php",                    SearchMode.PROVIDE_VOD),
            new ExtraSource("备暴风", "https://bfzyapi.com/api.php/provide/vod",                SearchMode.PROVIDE_VOD), // 无尽 wd 搜索被源站忽略，2026-12-25 换暴风
            new ExtraSource("备红牛", "https://www.hongniuzy2.com/api.php/provide/vod/from/hnm3u8", SearchMode.PROVIDE_VOD), // 官网域名无采集接口，接口域名 hongniuzy2.com

            // new ExtraSource("备3", "https://xxx.com/api.php/provide/vod",                       SearchMode.PROVIDE_VOD),
            // new ExtraSource("备4", "https://yyy.com",                                           SearchMode.SUGGEST),
    };

    // 主接口父分类（无数据），homeContent 里过滤掉
    private static final Set<String> HIDE_TYPE_IDS = new HashSet<>(Arrays.asList("1", "2", "3", "4"));

    // 首页分类排序：按此列表顺序优先展示，未列出的分类保持原相对顺序排在后面
    private static final List<String> CLASS_PRIORITY = Arrays.asList("国产剧", "大陆剧");

    // 成人内容关键词：分类名/视频名包含任意一个则屏蔽
    private static final String[] BLOCK_KEYWORDS = {
            "伦理", "三级", "色情", "写真", "热舞", "两性", "擦边",
            "成人", "情色", "福利", "AV", "av", "18+",
    };

    // 云播线路屏蔽开关：true = 只保留直链（m3u8/mp4），false = 全部保留
    private static final boolean BLOCK_CLOUD = true;

    // 副接口整体超时（毫秒）：所有副源并发，总等待不超过此值，慢源直接放弃不拖详情
    private static final int EXTRA_TIMEOUT_MS = 4500;

    // 副源搜索最多翻页数：精确条目常不在第1页（狂飙在巨浪第2页、红牛第4页）
    private static final int EXTRA_MAX_PAGES = 4;

    // 运行时副源列表 = 内置 SOURCES + 配置 ext 追加（见 init）
    private static volatile ExtraSource[] sources = SOURCES;

    // ========================================================
    // ==================== 配置区 结束 =======================
    // ========================================================

    private enum SearchMode {
        PROVIDE_VOD,
        SUGGEST,
        // 特殊接口：wd= + ac=detail 合并成一次请求直接返回匹配详情
        // （无需先搜索拿id再单独查详情），例如 1080zyku 的 apijson.php
        APIJSON_DETAIL
    }

    private static class ExtraSource {
        final String label;
        final String baseUrl;
        final SearchMode mode;
        // 可选：仅 SUGGEST 模式下用于指定详情接口的路径后缀，例如 "/from/dyttm3u8"
        // 用于在 baseUrl + "/api.php/provide/vod" 后面追加，指定采集线路
        final String detailPath;

        ExtraSource(String label, String baseUrl, SearchMode mode) {
            this(label, baseUrl, mode, "");
        }

        ExtraSource(String label, String baseUrl, SearchMode mode, String detailPath) {
            this.label = label;
            this.baseUrl = baseUrl;
            this.mode = mode;
            this.detailPath = detailPath == null ? "" : detailPath;
        }
    }

    private static class ExtraResult {
        final String label;
        final List<String[]> lines;
        ExtraResult(String label, List<String[]> lines) { this.label = label; this.lines = lines; }
    }

    /**
     * 加采集副源最方便的方式：不用改代码，在配置该站点的 ext 里写 JSON，刷新配置即生效：
     *   "ext": "{\"sources\":[{\"label\":\"备新源\",\"url\":\"https://xxx.com/api.php/provide/vod\",\"mode\":\"PROVIDE_VOD\"}]}"
     * mode 可选 PROVIDE_VOD（默认，url 填完整采集接口，可带 /from/线路）/ SUGGEST（url 只填根域名，
     * 可加 "detailPath":"/from/xxx"）/ APIJSON_DETAIL（搜索详情合一接口）。
     * ext 里的源追加在内置源之后；加 "replaceSources":true 则只用 ext 里的源。
     * 也可以改代码：在上方 SOURCES 数组追加一行 new ExtraSource(...)。
     */
    @Override
    public void init(Context context, String extend) throws Exception {
        sources = SOURCES;
        if (extend == null || !extend.trim().startsWith("{")) return;
        try {
            JSONObject ext = new JSONObject(extend);
            JSONArray arr = ext.optJSONArray("sources");
            if (arr == null || arr.length() == 0) return;
            List<ExtraSource> list = new ArrayList<>();
            if (!ext.optBoolean("replaceSources", false)) list.addAll(Arrays.asList(SOURCES));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", o.optString("name", "备源" + (i + 1)));
                String url = o.optString("url", o.optString("baseUrl"));
                if (url.isEmpty()) continue;
                SearchMode mode = SearchMode.PROVIDE_VOD;
                try { mode = SearchMode.valueOf(o.optString("mode", "PROVIDE_VOD").toUpperCase()); }
                catch (Exception ignored) { }
                list.add(new ExtraSource(label, url, mode, o.optString("detailPath")));
            }
            sources = list.toArray(new ExtraSource[0]);
            SpiderDebug.log("[Wsyzy] sources=" + sources.length + " (ext appended)");
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] ext parse failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            sources = SOURCES;
        }
    }

    // ========================================================
    // ==================== Spider 方法 =======================
    // ========================================================

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=list"));
        JSONArray classArr = root.optJSONArray("class");

        List<Class> classes = new ArrayList<>();
        List<String> classNames = new ArrayList<>(); // 与 classes 一一对应，仅用于排序，不依赖 Class 的 getter
        if (classArr != null) {
            for (int i = 0; i < classArr.length(); i++) {
                JSONObject c = classArr.getJSONObject(i);
                String tid = c.optString("type_id");
                String name = c.optString("type_name");
                if (HIDE_TYPE_IDS.contains(tid)) continue;
                if (isBlocked(name)) continue;
                classes.add(new Class(tid, name));
                classNames.add(name);
            }
        }

        sortClassesByPriority(classes, classNames);

        return Result.get().classes(classes).string();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=videolist&t=" + tid + "&pg=" + pg));
        JSONArray list = root.optJSONArray("list");

        List<Vod> vods = new ArrayList<>();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.getJSONObject(i);
                if (isBlocked(item.optString("vod_name"))) continue;
                vods.add(toVod(item));
            }
        }

        return Result.get()
                .page(root.optInt("page", 1), root.optInt("pagecount", 1),
                        root.optInt("limit", 20), root.optInt("total", vods.size()))
                .vod(vods)
                .string();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=detail&ids=" + ids.get(0)));
        JSONArray list = root.optJSONArray("list");
        if (list == null || list.length() == 0) return Result.get().string();

        JSONObject item = list.getJSONObject(0);
        String title = item.optString("vod_name");

        Vod vod = new Vod();
        vod.setVodId(item.optString("vod_id"));
        vod.setVodName(title);
        vod.setVodPic(item.optString("vod_pic"));
        vod.setTypeName(item.optString("type_name"));
        vod.setVodYear(item.optString("vod_year"));
        vod.setVodArea(item.optString("vod_area"));
        vod.setVodDirector(item.optString("vod_director"));
        vod.setVodActor(item.optString("vod_actor"));
        vod.setVodRemarks(item.optString("vod_remarks"));
        vod.setVodContent(item.optString("vod_content"));

        // 主线路
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        splitPlay(item.optString("vod_play_from"), item.optString("vod_play_url"), fromList, urlList, null);

        // 并发查所有副接口，整体截止 EXTRA_TIMEOUT_MS（旧版逐个 get 3 秒，慢源叠加拖详情）
        String year = item.optString("vod_year");
        String typeName = item.optString("type_name");
        int mainLines = fromList.size();
        ExtraSource[] srcs = sources;
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, srcs.length));
        // 按完成顺序收集：旧版按源顺序逐个 get，排前面的慢源吃掉截止时间后，
        // 后面已完成的源也被 break 丢弃（狂飙只剩主源一条的元凶）
        CompletionService<ExtraResult> completion = new ExecutorCompletionService<>(pool);
        for (ExtraSource src : srcs) {
            completion.submit((Callable<ExtraResult>) () -> searchExtra(src, title, year, typeName));
        }
        long deadline = System.currentTimeMillis() + EXTRA_TIMEOUT_MS;
        int collected = 0;
        while (collected < srcs.length) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            try {
                Future<ExtraResult> f = completion.poll(remain, TimeUnit.MILLISECONDS);
                if (f == null) break;
                collected++;
                ExtraResult r = f.get();
                for (String[] pair : r.lines) {
                    fromList.add(pair[0]);
                    urlList.add(pair[1]);
                }
            } catch (Exception e) {
                collected++;
                SpiderDebug.log("[Wsyzy] extra collect fail err=" + e.getMessage());
            }
        }
        if (collected < srcs.length) {
            SpiderDebug.log("[Wsyzy] extra deadline title=" + title + " collected=" + collected + "/" + srcs.length);
        }
        pool.shutdownNow();
        SpiderDebug.log("[Wsyzy] detail title=" + title + " mainLines=" + mainLines
                + " totalLines=" + fromList.size() + " from=" + fromList);

        vod.setVodPlayFrom(String.join("$$$", fromList));
        vod.setVodPlayUrl(String.join("$$$", urlList));

        List<Vod> resultVods = new ArrayList<>();
        resultVods.add(vod);
        return Result.get().vod(resultVods).string();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        String encodeKey = URLEncoder.encode(key, "UTF-8");
        List<Vod> vods = new ArrayList<>();

        // 优先 suggest 接口
        try {
            JSONObject root = new JSONObject(OkHttp.string(SEARCH_API + "&wd=" + encodeKey));
            JSONArray list = root.optJSONArray("list");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject it = list.getJSONObject(i);
                    if (isBlocked(it.optString("name"))) continue;
                    vods.add(searchToVod(it));
                }
            }
        } catch (Exception e) {
            System.out.println("⚠️ [主接口] suggest 搜索失败: " + e.getMessage());
        }

        // suggest 没结果则降级到主接口标准搜索
        if (vods.isEmpty()) {
            try {
                JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=videolist&wd=" + encodeKey));
                JSONArray list = root.optJSONArray("list");
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject it = list.getJSONObject(i);
                        if (isBlocked(it.optString("vod_name"))) continue;
                        vods.add(toVod(it));
                    }
                }
            } catch (Exception e) {
                System.out.println("❌ [主接口] 标准搜索也失败: " + e.getMessage());
            }
        }

        return Result.get().vod(vods).string();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return Result.get().parse(0).url(id).string();
    }

    // ========================================================
    // ==================== 内部辅助方法 ======================
    // ========================================================

    private static boolean isBlocked(String name) {
        if (name == null || name.isEmpty()) return false;
        for (String kw : BLOCK_KEYWORDS) {
            if (name.contains(kw)) return true;
        }
        return false;
    }

    private static boolean isDirectLink(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase();
        return lower.contains(".m3u8") || lower.contains(".mp4");
    }

    private static void splitPlay(String playFrom, String playUrl,
                                  List<String> fromOut, List<String> urlOut, String prefix) {
        if (playFrom == null || playUrl == null) return;
        String[] fromArr = playFrom.split("\\$\\$\\$");
        String[] urlArr = playUrl.split("\\$\\$\\$");
        int n = Math.min(fromArr.length, urlArr.length);

        for (int i = 0; i < n; i++) {
            String from = fromArr[i].trim();
            String episodes = urlArr[i].trim();
            if (from.isEmpty() || episodes.isEmpty()) continue;

            if (BLOCK_CLOUD) {
                String[] epArr = episodes.split("#");
                boolean hasDirectEp = false;
                for (String ep : epArr) {
                    String[] parts = ep.split("\\$");
                    String url = parts.length > 1 ? parts[parts.length - 1] : parts[0];
                    if (isDirectLink(url)) { hasDirectEp = true; break; }
                }
                if (!hasDirectEp) continue;
            }

            fromOut.add(prefix == null ? from : "[" + prefix + "]" + from);
            urlOut.add(episodes);
        }
    }

    private static Vod toVod(JSONObject item) {
        Vod vod = new Vod();
        vod.setVodId(item.optString("vod_id"));
        vod.setVodName(item.optString("vod_name"));
        vod.setVodPic(item.optString("vod_pic"));
        vod.setVodRemarks(item.optString("vod_remarks"));
        return vod;
    }

    private static Vod searchToVod(JSONObject item) {
        Vod vod = new Vod();
        vod.setVodId(item.optString("id"));
        vod.setVodName(item.optString("name"));
        vod.setVodPic(item.optString("pic"));
        vod.setVodRemarks("");
        return vod;
    }

    private static String normalize(String name) {
        if (name == null) return "";
        String s = name.trim().replaceAll("[\\s　]+", "");
        s = s.replaceAll("[（(][^（）()]*[）)]\\s*$", "");
        return s.toLowerCase();
    }

    // 按 CLASS_PRIORITY 顺序把指定分类置顶，其余分类保持原相对顺序（稳定排序）
    // 注意：Class 这个 bean 没有 getTypeName() 之类的 getter，只能构造时传入，
    // 所以排序不能反查 Class 对象取名字，改用调用方传入的平行 names 列表按下标排序。
    private static void sortClassesByPriority(List<Class> classes, List<String> names) {
        int n = classes.size();
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;

        Arrays.sort(idx, (i1, i2) -> {
            int p1 = CLASS_PRIORITY.indexOf(names.get(i1));
            int p2 = CLASS_PRIORITY.indexOf(names.get(i2));
            if (p1 == -1) p1 = Integer.MAX_VALUE;
            if (p2 == -1) p2 = Integer.MAX_VALUE;
            if (p1 != p2) return Integer.compare(p1, p2);
            return Integer.compare(i1, i2); // 优先级相同则保持原相对顺序，保证稳定排序
        });

        List<Class> sortedClasses = new ArrayList<>(n);
        for (int i : idx) sortedClasses.add(classes.get(i));
        classes.clear();
        classes.addAll(sortedClasses);
    }

    // 副源匹配：同名候选按类型一致+年份一致打分选最优，避免电视剧补到同名电影线路。
    // PROVIDE_VOD 用 ac=detail&wd= 一次拿搜索+线路（省一跳详情），精确条目不在第1页时
    // 并行补查第2..EXTRA_MAX_PAGES 页（狂飙：巨浪第2页、红牛第4页，旧版只查第1页全漏）。
    private static ExtraResult searchExtra(ExtraSource src, String title, String year, String typeName) {
        List<String[]> out = new ArrayList<>();
        long start = System.currentTimeMillis();
        String reason = "no-exact";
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
                        addLines(out, extraVod, src.label);
                        reason = out.isEmpty() ? "lines-filtered" : "hit";
                        break;
                    }
                }
            } else {
                // PROVIDE_VOD / APIJSON_DETAIL：ac=detail&wd= 搜索结果自带线路
                // 第1、2页并行查（精确条目常在第2页，串行翻页太慢），还没有再补第3、4页
                JSONObject best = searchExtraPages(src, wd, target, year, wantType, 1, 2);
                if (best == null) {
                    best = searchExtraPages(src, wd, target, year, wantType, 3, EXTRA_MAX_PAGES);
                }
                if (best != null) {
                    if (best.optString("vod_play_url").isEmpty()) {
                        // 个别源 detail&wd 不带线路，回退按 id 查详情
                        JSONObject dObj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&ids=" + best.optString("vod_id")));
                        JSONArray dList = dObj.optJSONArray("list");
                        if (dList != null && dList.length() > 0) best = dList.getJSONObject(0);
                    }
                    addLines(out, best, src.label);
                    reason = out.isEmpty() ? "lines-filtered" : "hit";
                }
            }
        } catch (Exception e) {
            reason = "error:" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
        SpiderDebug.log("[Wsyzy] extra src=" + src.label + " title=" + title + " lines=" + out.size()
                + " reason=" + reason + " cost=" + (System.currentTimeMillis() - start) + "ms");
        return new ExtraResult(src.label, out);
    }

    // 并行查 fromPage..toPage 页，返回最优精确候选（无则 null）
    private static JSONObject searchExtraPages(ExtraSource src, String wd, String target,
                                               String year, String wantType, int fromPage, int toPage) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, toPage - fromPage + 1));
        try {
            List<Future<JSONObject>> futures = new ArrayList<>();
            for (int pg = fromPage; pg <= toPage; pg++) {
                final int page = pg;
                futures.add(pool.submit((Callable<JSONObject>) () -> {
                    JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&wd=" + wd + "&pg=" + page));
                    return pickBest(obj.optJSONArray("list"), target, year, wantType, "vod_name");
                }));
            }
            JSONObject best = null;
            int bestScore = -1;
            for (Future<JSONObject> f : futures) {
                try {
                    JSONObject cand = f.get(EXTRA_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    if (cand == null) continue;
                    int score = year.isEmpty() || cand.optString("vod_year").isEmpty() ? 0
                            : (year.equals(cand.optString("vod_year")) ? 10 : -10);
                    if (score > bestScore) { bestScore = score; best = cand; }
                } catch (Exception e) {
                    SpiderDebug.log("[Wsyzy] extra page fail src=" + src.label + " err=" + e.getMessage());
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

    // 精确同名候选里选：类型不一致排除，年份一致优先
    private static JSONObject pickBest(JSONArray list, String target, String year, String wantType, String nameKey) {
        if (list == null) return null;
        JSONObject best = null;
        int bestScore = -1;
        for (int j = 0; j < list.length(); j++) {
            JSONObject it = list.optJSONObject(j);
            if (it == null || !target.equals(normalize(it.optString(nameKey)))) continue;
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
        splitPlay(vod.optString("vod_play_from"), vod.optString("vod_play_url"), fromOut, urlOut, label);
        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
    }

    // 资源站 type_name -> movie/tv；判不准返回空（不排除）。原在 DoubanWsyzy，删该类后移入本类，行为不变。
    static String classifyType(String typeName) {
        if (typeName == null || typeName.isEmpty()) return "";
        if (typeName.contains("电影") || typeName.endsWith("片")) return "movie";
        if (typeName.contains("剧") || typeName.contains("综艺") || typeName.contains("动漫")
                || typeName.contains("动画") || typeName.contains("纪录") || typeName.contains("记录")) return "tv";
        return "";
    }
}
