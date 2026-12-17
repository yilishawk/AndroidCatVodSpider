package com.github.catvod.spider;

import android.content.Context;
import android.text.TextUtils;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Util;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 玩偶哥哥共享站（maccms / DYXS2 模板）
 * <p>
 * 这是网盘分享聚合站：详情页只给 UC / 夸克 / 百度分享链接，
 * 可播地址由父类 Cloud 调用项目已有的网盘 spider 解析。
 * <p>
 * 分类：/vodshow/{tid}-{area}-{by}-{class}-{}-{letter}-{}-{}-{page}-{}-{}-{year}.html
 * 搜索：/vodsearch/{keyword}----------{page}---.html
 * 详情：/voddetail/{id}.html
 *
 * @author zhixc
 */
public class Wogg extends Cloud {

    private static final String HOST = "https://www.wogg.net";
    // 用户指定的八个片库（实测 ID，来自 /vodtype/x.html 导航）
    private static final String[] TIDS = {"1", "2", "44", "6", "3", "4", "46", "5"};
    private static final String[] NAMES = {"玩偶电影片库", "玩偶剧集片库", "臻彩视界片库", "短漫剧片库", "动漫片库", "综艺片库", "纪录片片库", "音乐片库"};

    private String siteUrl = HOST;

    private Map<String, String> getHeader() {
        Map<String, String> header = new HashMap<>();
        header.put("User-Agent", Util.CHROME);
        header.put("Referer", siteUrl + "/");
        return header;
    }

    private String get(String url) {
        try {
            return OkHttp.string(url, getHeader());
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        JsonObject ext = Json.safeObject(extend);
        // 可选：从 extend.site 里挑一个可用镜像；没有就走默认域名
        try {
            if (ext.has("site") && ext.get("site").isJsonArray()) {
                JsonArray sites = ext.getAsJsonArray("site");
                for (JsonElement e : sites) {
                    String url = e.getAsString().replaceAll("/+$", "");
                    String html = get(url + "/");
                    if (!TextUtils.isEmpty(html) && (html.contains("玩偶") || html.contains("片库"))) {
                        siteUrl = url;
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        super.init(context, extend);
    }

    @Override
    public String homeContent(boolean filter) {
        List<Class> classes = new ArrayList<>();
        for (int i = 0; i < TIDS.length; i++) classes.add(new Class(TIDS[i], NAMES[i]));
        LinkedHashMap<String, List<Filter>> filters = buildFilters();
        if (filters.isEmpty()) return Result.string(classes, new ArrayList<Vod>());
        return Result.get().classes(classes).filters(filters).string();
    }

    /**
     * 从剧集分类页提取筛选。URL 段索引：1=地区 2=排序 3=剧情 5=字母 11=年份
     * filter 的 key 用段索引，categoryContent 收到 extend 后按索引回填。
     */
    private LinkedHashMap<String, List<Filter>> buildFilters() {
        LinkedHashMap<String, List<Filter>> filters = new LinkedHashMap<>();
        try {
            Document doc = Jsoup.parse(get(siteUrl + "/vodshow/2-----------.html"));
            for (Element box : doc.select("div.library-box")) {
                Element first = box.selectFirst("a.library-item-first");
                if (first == null) continue;
                String title = first.text().trim();
                String key;
                if (title.contains("剧情")) key = "3";
                else if (title.contains("地区")) key = "1";
                else if (title.contains("时间")) key = "11";
                else if (title.contains("字母")) key = "5";
                else if (title.contains("排序")) key = "2";
                else continue;
                List<Filter.Value> values = new ArrayList<>();
                values.add(new Filter.Value("全部", ""));
                for (Element a : box.select("div.library-list a.library-item")) {
                    String name = a.attr("title");
                    if (TextUtils.isEmpty(name)) name = a.text().trim();
                    if (TextUtils.isEmpty(name)) continue;
                    values.add(new Filter.Value(name, pathValue(a.attr("href"), Integer.parseInt(key))));
                }
                if (values.size() > 1) {
                    List<Filter> group = new ArrayList<>();
                    group.add(new Filter(key, title, values));
                    filters.put(key, group);
                }
            }
        } catch (Exception e) {
            SpiderDebugFilter("Wogg 筛选解析失败:" + e.getMessage());
        }
        return filters;
    }

    private void SpiderDebugFilter(String msg) {
        try {
            com.github.catvod.crawler.SpiderDebug.log(msg);
        } catch (Exception ignored) {
        }
    }

    /** 从筛选链接中取第 index 段的值（已是 URL 编码，直接回填） */
    private String pathValue(String href, int index) {
        try {
            int pos = href.indexOf("/vodshow/");
            if (pos < 0) return "";
            String[] seg = href.substring(pos + 9).replace(".html", "").split("-", -1);
            return seg.length > index ? seg[index] : "";
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        String[] urlParams = new String[]{"", "", "", "", "", "", "", "", "1", "", "", ""};
        urlParams[0] = tid;
        urlParams[8] = pg;
        if (extend != null) {
            for (String key : extend.keySet()) {
                try {
                    int index = Integer.parseInt(key);
                    if (index >= 0 && index < urlParams.length && !TextUtils.isEmpty(extend.get(key))) {
                        urlParams[index] = extend.get(key);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        String url = siteUrl + "/vodshow/" + String.join("-", urlParams) + ".html";
        Document doc = Jsoup.parse(get(url));
        int page = 1;
        try { page = Integer.parseInt(pg); } catch (Exception ignored) { }
        int total = parseTotal(doc);
        int limit = 72;
        int count = total <= 0 ? 1 : (total + limit - 1) / limit;
        return Result.get().vod(parseVodListFromDoc(doc)).page(page, count, limit, total).string();
    }

    /** 页面底部脚本里 mac_total('数字') 给出总条数，取不到就退回 0 */
    private int parseTotal(Document doc) {
        String html = doc.html();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\.mac_total\"\\)\\.text\\('(\\d+)'\\)").matcher(html);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
        }
        return 0;
    }

    private List<Vod> parseVodListFromDoc(Document doc) {
        List<Vod> list = new ArrayList<>();
        Elements elements = doc.select(".module-items .module-item");
        for (Element e : elements) {
            Element a = e.selectFirst(".module-item-pic a[href], .video-name a[href]");
            if (a == null) continue;
            String vodId = a.attr("href");
            if (TextUtils.isEmpty(vodId)) continue;
            Element img = e.selectFirst(".module-item-pic img");
            String vodPic = img != null ? attr(img, "data-src", "src") : "";
            Element nameEl = e.selectFirst(".video-name");
            String vodName = nameEl != null ? nameEl.text().trim() : a.attr("title");
            Element remarksEl = e.selectFirst(".module-item-text");
            String vodRemarks = remarksEl != null ? remarksEl.text().trim() : "";
            list.add(new Vod(vodId, vodName, vodPic, vodRemarks));
        }
        return list;
    }

    private String attr(Element e, String first, String second) {
        String v = e.attr(first);
        return TextUtils.isEmpty(v) ? e.attr(second) : v;
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        String vodId = ids.get(0);
        String path = vodId.startsWith("/") ? vodId : "/voddetail/" + vodId + ".html";
        Document doc = Jsoup.parse(get(siteUrl + path));

        Vod item = new Vod();
        item.setVodId(vodId);
        Element title = doc.selectFirst(".video-info-header .page-title");
        item.setVodName(title != null ? title.text().trim() : "");
        Element img = doc.selectFirst(".video-cover img, .module-item-pic img");
        if (img != null) item.setVodPic(attr(img, "data-src", "src"));
        Elements tags = doc.select(".video-info-header a.tag-link");
        if (!tags.isEmpty()) item.setVodArea(tags.last().text().trim());
        item.setTypeName(String.join(",", doc.select(".video-info-header div.tag-link a").eachText()));

        // 网盘分享链接：交给父类 Cloud 解析成可播地址（需在各网盘设置里登录）
        List<String> shareLinks = new ArrayList<>();
        for (String link : doc.select(".module-row-text").eachAttr("data-clipboard-text")) {
            link = link.trim();
            if (link.startsWith("http") && !shareLinks.contains(link)) shareLinks.add(link);
        }
        SpiderDebugFilter("Wogg 详情网盘链接数:" + shareLinks.size());
        if (!shareLinks.isEmpty()) {
            item.setVodPlayUrl(super.detailContentVodPlayUrl(shareLinks));
            item.setVodPlayFrom(super.detailContentVodPlayFrom(shareLinks));
        }

        Elements elements = doc.select(".video-info-items");
        for (Element e : elements) {
            Element label = e.selectFirst(".video-info-itemtitle");
            Element value = e.selectFirst(".video-info-item");
            if (label == null || value == null) continue;
            String t = label.text().trim();
            if (t.contains("导演")) item.setVodDirector(String.join(",", value.select("a").eachText()));
            else if (t.contains("主演")) item.setVodActor(String.join(",", value.select("a").eachText()));
            else if (t.contains("年代")) {
                Element a = value.selectFirst("a");
                if (a != null) item.setVodYear(a.text().trim());
            } else if (t.contains("集数")) item.setVodRemarks(value.text().trim());
            else if (t.contains("剧情")) {
                Element full = value.selectFirst(".sqjj_a");
                item.setVodContent((full != null ? full.text() : value.text()).replace("[收起部分]", "").replace("[展开全部]", "").trim());
            }
        }
        return Result.string(item);
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return searchContent(key, pg);
    }

    private String searchContent(String key, String pg) {
        String kw;
        try { kw = URLEncoder.encode(key, "UTF-8"); } catch (Exception e) { kw = key; }
        String url = siteUrl + "/vodsearch/" + kw + "----------" + pg + "---.html";
        Document doc = Jsoup.parse(get(url));
        List<Vod> list = new ArrayList<>();
        for (Element item : doc.select(".module-search-item")) {
            Element a = item.selectFirst("a.video-serial[href], h3 a[href]");
            if (a == null) continue;
            String name = a.attr("title");
            if (TextUtils.isEmpty(name)) name = a.text().trim();
            Element img = item.selectFirst(".module-item-pic img, img");
            String pic = img != null ? attr(img, "data-src", "src") : "";
            Element serial = item.selectFirst("a.video-serial");
            String remark = serial != null ? serial.text().trim() : "";
            list.add(new Vod(a.attr("href"), name, pic, remark));
        }
        return Result.string(list);
    }
}
