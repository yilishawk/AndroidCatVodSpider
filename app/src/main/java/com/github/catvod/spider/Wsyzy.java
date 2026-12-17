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
import java.util.Arrays;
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

    // 豆瓣接口（展示层）
    private static final String DOUBAN_SITE = "https://frodo.douban.com/api/v2";
    private static final String DOUBAN_APIKEY = "?apikey=0ac44ae016490db2204ce0a042db2916";

    // 副接口列表：原主接口已移入这里
    // SearchMode.PROVIDE_VOD     → ?ac=videolist&wd=  （标准苹果CMS采集接口）
    // SearchMode.SUGGEST         → /index.php/ajax/suggest.html?mid=1&wd=
    // SearchMode.APIJSON_DETAIL  → ?wd=xxx&ac=detail
    private static final ExtraSource[] SOURCES = {
            // 原主接口
            new ExtraSource("主源", "http://caiji.jjzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),

            new ExtraSource("备芒果", "https://caiji.mgzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备巨浪", "https://api.juliang.live/api/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备电影天堂", "https://api.dyttcj.com", SearchMode.SUGGEST, "/from/dyttm3u8"),
            new ExtraSource("备1080资源", "https://api.yyzy-tv.vip/inc/apijson.php", SearchMode.PROVIDE_VOD),
            new ExtraSource("备无尽", "https://api.wujinapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备红牛", "https://hongniuziyuan.com", SearchMode.PROVIDE_VOD, "/from/hnm3u8"),
    };

    // 成人内容关键词：分类名/视频名包含任意一个则屏蔽
    private static final String[] BLOCK_KEYWORDS = {
            "伦理", "三级", "色情", "写真", "热舞", "两性", "擦边",
            "成人", "情色", "福利", "AV", "av", "18+",
    };

    // 云播线路屏蔽开关：true = 只保留直链（m3u8/mp4），false = 全部保留
    private static final boolean BLOCK_CLOUD = true;

    // 副接口每个超时时间（秒）
    private static final int EXTRA_TIMEOUT = 3;

    // ========================================================
    // ==================== 配置区 结束 =======================
    // ========================================================

    private enum SearchMode {
        PROVIDE_VOD,
        SUGGEST,
        APIJSON_DETAIL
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

    // ========================================================
    // ==================== Spider 方法 =======================
    // ========================================================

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
                String sort = (extend != null && extend.get("sort") != null) ? extend.get("sort") : "recommend";
                String area = (extend != null && extend.get("area") != null) ? extend.get("area") : "全部";
                cateUrl = DOUBAN_SITE + "/movie/hot_gaia" + DOUBAN_APIKEY
                        + "&sort=" + sort + "&area=" + URLEncoder.encode(area) + "&start=" + start + "&count=20";
                break;
            case "tv_hot":
                String type = (extend != null && extend.get("type") != null) ? extend.get("type") : "tv_hot";
                cateUrl = DOUBAN_SITE + "/subject_collection/" + type + "/items" + DOUBAN_APIKEY
                        + "&start=" + start + "&count=20";
                itemKey = "subject_collection_items";
                break;
            case "show_hot":
                String showType = (extend != null && extend.get("type") != null) ? extend.get("type") : "show_hot";
                cateUrl = DOUBAN_SITE + "/subject_collection/" + showType + "/items" + DOUBAN_APIKEY
                        + "&start=" + start + "&count=20";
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
        String doubanId = rawId.startsWith("msearch:") ? rawId.substring(8) : rawId;

        // 1. 用豆瓣拿元数据
        Vod vod = new Vod();
        vod.setVodId(rawId);
        String title = "";
        try {
            // 先尝试 movie，再尝试 tv
            String detailUrl = DOUBAN_SITE + "/movie/" + doubanId + DOUBAN_APIKEY;
            String body = OkHttp.string(detailUrl, getDoubanHeader());
            JSONObject item = new JSONObject(body);
            if (item.has("msg") || item.optInt("code", 0) != 0) {
                detailUrl = DOUBAN_SITE + "/tv/" + doubanId + DOUBAN_APIKEY;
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
                vod.setVodRemarks("评分：" + item.getJSONObject("rating").optString("value"));
            } catch (Exception ignore) {}
            vod.setVodContent(item.optString("intro"));
        } catch (Exception e) {
            System.out.println("⚠️ [豆瓣] 详情失败: " + e.getMessage());
        }

        if (title == null || title.isEmpty()) {
            return Result.get().vod(vod).string();
        }

        // 2. 并发查所有副接口拿播放地址
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, SOURCES.length));
        List<Future<List<String[]>>> futures = new ArrayList<>();
        for (int i = 0; i < SOURCES.length; i++) {
            final int idx = i;
            final String t = title;
            futures.add(pool.submit((Callable<List<String[]>>) () -> searchExtra(idx, t)));
        }
        for (Future<List<String[]>> f : futures) {
            try {
                for (String[] pair : f.get(EXTRA_TIMEOUT, TimeUnit.SECONDS)) {
                    fromList.add(pair[0]);
                    urlList.add(pair[1]);
                }
            } catch (Exception e) {
                System.out.println("⚠️ [多源] 副接口超时/失败: " + e.getMessage());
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
                + "&q=" + URLEncoder.encode(key) + "&start=" + start + "&count=20";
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

    // ========================================================
    // ==================== 内部辅助方法 ======================
    // ========================================================

    private List<Vod> parseDoubanList(JSONArray items) {
        List<Vod> list = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            try {
                JSONObject item = items.getJSONObject(i);
                String name = item.optString("title");
                if (isBlocked(name)) continue;
                String vodId = "msearch:" + item.optString("id");
                String pic = getDoubanPic(item);
                String remark = getDoubanRating(item);
                list.add(new Vod(vodId, name, pic, remark));
            } catch (Exception ignore) {}
        }
        return list;
    }

    private String getDoubanRating(JSONObject item) {
        try {
            return "评分：" + item.getJSONObject("rating").optString("value");
        } catch (Exception e) {
            return "";
        }
    }

    private String getDoubanPic(JSONObject item) {
        try {
            JSONObject pic = item.optJSONObject("pic");
            if (pic != null) {
                return pic.optString("normal") + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
            }
            // 详情接口可能是 cover
            JSONObject cover = item.optJSONObject("cover");
            if (cover != null) {
                return cover.optString("url") + "@Referer=https://api.douban.com/@User-Agent=" + Util.CHROME;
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
                JSONObject o = arr.getJSONObject(i);
                if (i > 0) sb.append(",");
                sb.append(o.optString("name"));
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
                String[] epArr = episodes.split("#");
                boolean hasDirectEp = false;
                for (String ep : epArr) {
                    String[] parts = ep.split("\\$");
                    String url = parts.length > 1 ? parts[parts.length - 1] : parts[0];
                    if (isDirectLink(url)) {
                        hasDirectEp = true;
                        break;
                    }
                }
                if (!hasDirectEp) continue;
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

    private static List<String[]> searchExtra(int idx, String title) {
        List<String[]> out = new ArrayList<>();
        ExtraSource src = SOURCES[idx];
        try {
            String wd = URLEncoder.encode(title, "UTF-8");
            String target = normalize(title);

            if (src.mode == SearchMode.APIJSON_DETAIL) {
                String url = src.baseUrl + "?wd=" + wd + "&ac=detail";
                JSONObject obj = new JSONObject(OkHttp.string(url));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject extraVod = list.getJSONObject(j);
                        if (!target.equals(normalize(extraVod.optString("vod_name")))) continue;
                        List<String> fromOut = new ArrayList<>();
                        List<String> urlOut = new ArrayList<>();
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"), fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                        break;
                    }
                }
                return out;
            }

            String matchId = null;

            if (src.mode == SearchMode.SUGGEST) {
                String suggestUrl = src.baseUrl + "/index.php/ajax/suggest.html?mid=1&wd=" + wd;
                JSONObject obj = new JSONObject(OkHttp.string(suggestUrl));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (target.equals(normalize(it.optString("name")))) {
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
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"), fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                    }
                }
            } else {
                JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=videolist&wd=" + wd));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (target.equals(normalize(it.optString("vod_name")))) {
                            matchId = it.optString("vod_id");
                            break;
                        }
                    }
                }
                if (matchId != null) {
                    JSONObject dObj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&ids=" + matchId));
                    JSONArray dList = dObj.optJSONArray("list");
                    if (dList != null && dList.length() > 0) {
                        JSONObject extraVod = dList.getJSONObject(0);
                        List<String> fromOut = new ArrayList<>();
                        List<String> urlOut = new ArrayList<>();
                        splitPlay(extraVod.optString("vod_play_from"), extraVod.optString("vod_play_url"), fromOut, urlOut, src.label);
                        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("❌ [多源] " + src.label + " 查询异常: " + e.getMessage());
        }
        return out;
    }
}
