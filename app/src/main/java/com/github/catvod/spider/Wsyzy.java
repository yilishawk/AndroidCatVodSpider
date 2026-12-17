package com.github.catvod.spider;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class Wsyzy extends Spider {

    // ========================================================
    // ==================== 配置区 开始 =======================
    // ========================================================

    private static final String DOUBAN_SITE = "https://frodo.douban.com/api/v2";
    private static final String DOUBAN_APIKEY = "?apikey=0ac44ae016490db2204ce0a042db2916";

    private static final ExtraSource[] SOURCES = {
            new ExtraSource("主源", "http://caiji.jjzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备芒果", "https://caiji.mgzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备巨浪", "https://api.juliang.live/api/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备电影天堂", "https://api.dyttcj.com", SearchMode.SUGGEST, "/from/dyttm3u8"),
            new ExtraSource("备1080资源", "https://api.yyzy-tv.vip/inc/apijson.php", SearchMode.PROVIDE_VOD),
            new ExtraSource("备无尽", "https://api.wujinapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备红牛", "https://hongniuziyuan.com", SearchMode.PROVIDE_VOD, "/from/hnm3u8"),
    };

    private static final String[] BLOCK_KEYWORDS = {
            "伦理", "三级", "色情", "写真", "热舞", "两性", "擦边",
            "成人", "情色", "福利", "AV", "av", "18+",
    };

    private static final boolean BLOCK_CLOUD = true;
    private static final int EXTRA_TIMEOUT = 4;

    // ========================================================
    // ==================== 配置区 结束 =======================
    // ========================================================

    private enum SearchMode {
        PROVIDE_VOD, SUGGEST, APIJSON_DETAIL
    }

    private static class ExtraSource {
        final String label;
        final String baseUrl;
        final SearchMode mode;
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

    private Map<String, String> getDoubanHeader() {
        Map<String, String> header = new HashMap<>();
        header.put("Host", "frodo.douban.com");
        header.put("Connection", "Keep-Alive");
        header.put("Referer", "https://servicewechat.com/wx2f9b06c1de1ccfca/84/page-frame.html");
        header.put("User-Agent", "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/53.0.2785.143 Safari/537.36 MicroMessenger/7.0.9.501 NetType/WIFI MiniProgramEnv/Windows WindowsWechat");
        return header;
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        List<Class> classes = new ArrayList<>();
        classes.add(new Class("hot_gaia", "热门电影"));
        classes.add(new Class("tv_hot", "热播剧集"));
        classes.add(new Class("show_hot", "热播综艺"));
        return Result.get().classes(classes).string();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        int start = (Integer.parseInt(pg) - 1) * 20;
        String cateUrl;
        String itemKey = "items";

        switch (tid) {
            case "hot_gaia":
                cateUrl = DOUBAN_SITE + "/movie/hot_gaia" + DOUBAN_APIKEY + "&sort=recommend&start=" + start + "&count=20";
                break;
            case "tv_hot":
                cateUrl = DOUBAN_SITE + "/subject_collection/tv_hot/items" + DOUBAN_APIKEY + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "show_hot":
                cateUrl = DOUBAN_SITE + "/subject_collection/show_hot/items" + DOUBAN_APIKEY + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            default:
                cateUrl = DOUBAN_SITE + "/movie/hot_gaia" + DOUBAN_APIKEY + "&sort=recommend&start=" + start + "&count=20";
                break;
        }

        JSONObject object = new JSONObject(OkHttp.string(cateUrl, getDoubanHeader()));
        JSONArray array = object.optJSONArray(itemKey);
        if (array == null) array = new JSONArray();
        List<Vod> list = parseDoubanList(array);
        int page = Integer.parseInt(pg);
        return Result.get().vod(list).page(page, Integer.MAX_VALUE, 20, Integer.MAX_VALUE).string();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        String rawId = ids.get(0);
        // 格式: msearch:movie:123  或  msearch:tv:456  或 旧格式 msearch:123
        String type = "movie";
        String doubanId = rawId;
        if (rawId.startsWith("msearch:")) {
            String rest = rawId.substring(8);
            String[] parts = rest.split(":", 2);
            if (parts.length == 2) {
                type = parts[0];
                doubanId = parts[1];
            } else {
                doubanId = rest;
            }
        }

        Vod vod = new Vod();
        vod.setVodId(rawId);
        String title = "";

        try {
            String path = ("tv".equals(type) || "show".equals(type)) ? "/tv/" : "/movie/";
            String detailUrl = DOUBAN_SITE + path + doubanId + DOUBAN_APIKEY;
            String body = OkHttp.string(detailUrl, getDoubanHeader());
            JSONObject item = new JSONObject(body);

            // 若 movie 失败再试 tv
            if (item.has("code") && item.optInt("code") != 0) {
                path = "/tv/";
                detailUrl = DOUBAN_SITE + path + doubanId + DOUBAN_APIKEY;
                body = OkHttp.string(detailUrl, getDoubanHeader());
                item = new JSONObject(body);
            }

            title = item.optString("title");
            vod.setVodName(title);
            vod.setVodPic(getDoubanPic(item));
            vod.setTypeName(joinArray(item.optJSONArray("genres")));
            vod.setVodYear(item.optString("year"));
            vod.setVodArea(joinArray(item.optJSONArray("countries")));
            vod.setVodDirector(joinNames(item.optJSONArray("directors")));
            vod.setVodActor(joinNames(item.optJSONArray("actors")));
            try {
                double score = item.getJSONObject("rating").optDouble("value", 0);
                if (score > 0) vod.setVodRemarks("评分：" + score);
            } catch (Exception ignore) {}
            vod.setVodContent(item.optString("intro"));
        } catch (Exception e) {
            System.out.println("⚠️ [豆瓣] 详情失败: " + e.getMessage());
        }

        // 没有标题就无法搜线路
        if (title == null || title.isEmpty()) {
            List<Vod> empty = new ArrayList<>();
            empty.add(vod);
            return Result.get().vod(empty).string();
        }

        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, SOURCES.length));
        List<Future<List<String[]>>> futures = new ArrayList<>();
        final String finalTitle = title;
        for (int i = 0; i < SOURCES.length; i++) {
            final int idx = i;
            futures.add(pool.submit((Callable<List<String[]>>) () -> searchExtra(idx, finalTitle)));
        }
        for (Future<List<String[]>> f : futures) {
            try {
                for (String[] pair : f.get(EXTRA_TIMEOUT, TimeUnit.SECONDS)) {
                    fromList.add(pair[0]);
                    urlList.add(pair[1]);
                }
            } catch (Exception e) {
                System.out.println("⚠️ [多源] 超时/失败: " + e.getMessage());
            }
        }
        pool.shutdownNow();

        vod.setVodPlayFrom(String.join("$$$", fromList));
        vod.setVodPlayUrl(String.join("$$$", urlList));

        List<Vod> resultVods = new ArrayList<>();
        resultVods.add(vod);
        return Result.get().vod(resultVods).string();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        int start = (Integer.parseInt(pg) - 1) * 20;
        String url = DOUBAN_SITE + "/search/movie" + DOUBAN_APIKEY
                + "&q=" + URLEncoder.encode(key, "UTF-8") + "&start=" + start + "&count=20";
        JSONObject object = new JSONObject(OkHttp.string(url, getDoubanHeader()));
        JSONArray array = object.optJSONArray("items");
        if (array == null) array = new JSONArray();
        List<Vod> list = parseDoubanList(array);
        int page = Integer.parseInt(pg);
        return Result.get().vod(list).page(page, Integer.MAX_VALUE, 20, Integer.MAX_VALUE).string();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return Result.get().parse(0).url(id).string();
    }

    // ==================== 解析豆瓣列表（兼容列表页 + 搜索页） ====================

    private List<Vod> parseDoubanList(JSONArray items) {
        List<Vod> list = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            try {
                JSONObject raw = items.getJSONObject(i);
                // 搜索结果在 target 里，列表页是平铺
                JSONObject item = raw.has("target") ? raw.getJSONObject("target") : raw;

                String name = item.optString("title");
                if (name.isEmpty() || isBlocked(name)) continue;

                String id = item.optString("id");
                if (id.isEmpty()) id = raw.optString("target_id");

                // 类型：列表有 type，搜索有 target_type
                String type = item.optString("type");
                if (type.isEmpty()) type = raw.optString("target_type");
                if (type.isEmpty()) {
                    String uri = item.optString("uri");
                    if (uri.contains("/tv/")) type = "tv";
                    else type = "movie";
                }
                // show 也当 tv 处理
                if ("show".equals(type)) type = "tv";

                String vodId = "msearch:" + type + ":" + id;
                String pic = getDoubanPic(item);
                String remark = getDoubanRating(item);
                list.add(new Vod(vodId, name, pic, remark));
            } catch (Exception ignore) {}
        }
        return list;
    }

    private String getDoubanRating(JSONObject item) {
        try {
            double v = item.getJSONObject("rating").optDouble("value", 0);
            return v > 0 ? "评分：" + v : "";
        } catch (Exception e) {
            return "";
        }
    }

    private String getDoubanPic(JSONObject item) {
        try {
            // 列表页
            JSONObject pic = item.optJSONObject("pic");
            if (pic != null) {
                String u = pic.optString("normal");
                if (!u.isEmpty()) return u + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
            }
            // 详情 / 搜索
            String coverUrl = item.optString("cover_url");
            if (!coverUrl.isEmpty()) {
                return coverUrl + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
            }
            JSONObject cover = item.optJSONObject("cover");
            if (cover != null) {
                JSONObject image = cover.optJSONObject("image");
                if (image != null) {
                    JSONObject normal = image.optJSONObject("normal");
                    if (normal != null) {
                        String u = normal.optString("url");
                        if (!u.isEmpty()) return u + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
                    }
                }
            }
        } catch (Exception ignore) {}
        return "";
    }

    private String joinArray(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            if (i > 0) sb.append(",");
            sb.append(arr.optString(i));
        }
        return sb.toString();
    }

    private String joinNames(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            try {
                if (i > 0) sb.append(",");
                sb.append(arr.getJSONObject(i).optString("name"));
            } catch (Exception ignore) {}
        }
        return sb.toString();
    }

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
                boolean hasDirect = false;
                for (String ep : episodes.split("#")) {
                    String[] parts = ep.split("\\$");
                    String u = parts.length > 1 ? parts[parts.length - 1] : parts[0];
                    if (isDirectLink(u)) {
                        hasDirect = true;
                        break;
                    }
                }
                if (!hasDirect) continue;
            }
            fromOut.add(prefix == null ? from : "[" + prefix + "]" + from);
            urlOut.add(episodes);
        }
    }

    private static String normalize(String name) {
        if (name == null) return "";
        String s = name.trim().replaceAll("[\\s　]+", "");
        s = s.replaceAll("[（(][^（）()]*[）)]\\s*$", "");
        return s.toLowerCase();
    }

    /** 匹配：精确 > 包含 */
    private static boolean nameMatch(String sourceName, String target) {
        String n = normalize(sourceName);
        if (n.isEmpty() || target.isEmpty()) return false;
        if (n.equals(target)) return true;
        return n.contains(target) || target.contains(n);
    }

    private static List<String[]> searchExtra(int idx, String title) {
        List<String[]> out = new ArrayList<>();
        ExtraSource src = SOURCES[idx];
        try {
            String wd = URLEncoder.encode(title, "UTF-8");
            String target = normalize(title);
            String matchId = null;

            if (src.mode == SearchMode.APIJSON_DETAIL) {
                JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?wd=" + wd + "&ac=detail"));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject extraVod = list.getJSONObject(j);
                        if (!nameMatch(extraVod.optString("vod_name"), target)) continue;
                        List<String> fromOut = new ArrayList<>();
                        List<String> urlOut = new ArrayList<>();
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"),
                                fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++)
                            out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                        break;
                    }
                }
                return out;
            }

            if (src.mode == SearchMode.SUGGEST) {
                JSONObject obj = new JSONObject(OkHttp.string(
                        src.baseUrl + "/index.php/ajax/suggest.html?mid=1&wd=" + wd));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (nameMatch(it.optString("name"), target)) {
                            matchId = it.optString("id");
                            break;
                        }
                    }
                }
                if (matchId != null) {
                    String detailBase = src.baseUrl + "/api.php/provide/vod" + src.detailPath;
                    JSONObject dObj = new JSONObject(OkHttp.string(detailBase + "?ac=detail&ids=" + matchId));
                    JSONArray dList = dObj.optJSONArray("list");
                    if (dList != null && dList.length() > 0) {
                        JSONObject extraVod = dList.getJSONObject(0);
                        List<String> fromOut = new ArrayList<>();
                        List<String> urlOut = new ArrayList<>();
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"),
                                fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++)
                            out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                    }
                }
            } else { // PROVIDE_VOD
                JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=videolist&wd=" + wd));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (nameMatch(it.optString("vod_name"), target)) {
                            matchId = it.optString("vod_id");
                            break;
                        }
                    }
                    // 没有精确/包含时，取第一条（常见同名资源）
                    if (matchId == null && list.length() > 0) {
                        matchId = list.getJSONObject(0).optString("vod_id");
                    }
                }
                if (matchId != null) {
                    JSONObject dObj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&ids=" + matchId));
                    JSONArray dList = dObj.optJSONArray("list");
                    if (dList != null && dList.length() > 0) {
                        JSONObject extraVod = dList.getJSONObject(0);
                        List<String> fromOut = new ArrayList<>();
                        List<String> urlOut = new ArrayList<>();
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"),
                                fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++)
                            out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("❌ [多源] " + src.label + " 异常: " + e.getMessage());
        }
        return out;
    }
}
