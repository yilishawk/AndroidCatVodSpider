package com.github.catvod.spider;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SiniTV（sinitv.cc）轻量源：只供 DuBoKuPlus 融合调用，不进 index.json、不成独立站点，
 * 无分类/首页。印尼语苹果CMS，服务端渲染无验证码，采集 API 域名未授权，只能爬页面。
 * 站内标题多为英文/印尼语（如搜「两京十五日」返回 "River of No Return Musim ke 1"），
 * 中文名只在搜索索引里；融合匹配对本源信任搜索结果、只用详情年份复核（见 DuBoKuPlus）。
 * 播放页 player_aaaa encrypt:0，url 直接是 m3u8，parse=0。
 * 换域名只改 HOST 一处。
 */
public class Sini extends Spider {

    private static final String HOST = "https://sinitv.cc";
    private static final String UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36";

    // 搜索结果卡片：详情链接 + title，紧跟的 data-src 为海报
    private static final Pattern SEARCH_ITEM = Pattern.compile(
            "href=\"/voddetail/(\\d+)\\.html\"\\s+title=\"([^\"]*)\"(?:(?!</a>).)*?data-src=\"([^\"]*)\"",
            Pattern.DOTALL);
    private static final Pattern SEARCH_LINK = Pattern.compile(
            "href=\"/voddetail/(\\d+)\\.html\"\\s+title=\"([^\"]*)\"");
    private static final Pattern DETAIL_YEAR = Pattern.compile("年份：</em>\\s*((?:19|20)\\d{2})");
    private static final Pattern DETAIL_TITLE = Pattern.compile("<title>([^<|]+)");
    private static final Pattern EPISODE = Pattern.compile(
            "href=\"(/vodplay/\\d+-\\d+-\\d+\\.html)\"[^>]*>([^<]*)</a>");
    private static final Pattern PLAYER_URL = Pattern.compile(
            "player_aaaa\\s*=\\s*\\{.*?\"url\"\\s*:\\s*\"([^\"]+)\"", Pattern.DOTALL);

    private Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", UA);
        headers.put("Referer", HOST + "/");
        return headers;
    }

    @Override
    public String searchContent(String key, boolean quick) {
        try {
            String url = HOST + "/vodsearch/-------------.html?wd="
                    + URLEncoder.encode(key, "UTF-8");
            String html = OkHttp.string(url, headers());
            JSONArray list = new JSONArray();
            if (html != null && !html.isEmpty()) {
                Set<String> seen = new HashSet<>();
                Matcher m = SEARCH_ITEM.matcher(html);
                while (m.find()) {
                    String id = m.group(1);
                    if (!seen.add(id)) continue;
                    JSONObject vod = new JSONObject();
                    vod.put("vod_id", id);
                    vod.put("vod_name", unescape(m.group(2).trim()));
                    vod.put("vod_pic", m.group(3));
                    list.put(vod);
                }
                if (list.length() == 0) {
                    // 卡片结构变化时的兜底：只取链接+标题
                    Matcher fallback = SEARCH_LINK.matcher(html);
                    while (fallback.find()) {
                        String id = fallback.group(1);
                        if (!seen.add(id)) continue;
                        JSONObject vod = new JSONObject();
                        vod.put("vod_id", id);
                        vod.put("vod_name", unescape(fallback.group(2).trim()));
                        vod.put("vod_pic", "");
                        list.put(vod);
                    }
                }
            }
            SpiderDebug.log("[SiniTV] search key=" + key + " hits=" + list.length());
            JSONObject result = new JSONObject();
            result.put("list", list);
            return result.toString();
        } catch (Throwable e) {
            SpiderDebug.log("[SiniTV] search failed key=" + key + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return "{\"list\":[]}";
        }
    }

    @Override
    public String detailContent(List<String> ids) {
        try {
            String vodId = ids.get(0);
            String html = OkHttp.string(HOST + "/voddetail/" + vodId + ".html", headers());
            if (html == null || html.isEmpty()) return "{\"list\":[]}";

            String year = "";
            Matcher yearMatcher = DETAIL_YEAR.matcher(html);
            if (yearMatcher.find()) year = yearMatcher.group(1);

            String name = "";
            Matcher titleMatcher = DETAIL_TITLE.matcher(html);
            if (titleMatcher.find()) name = unescape(titleMatcher.group(1).trim());

            List<String> episodes = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            Matcher epMatcher = EPISODE.matcher(html);
            while (epMatcher.find()) {
                String path = epMatcher.group(1);
                if (!seen.add(path)) continue;
                String epName = epMatcher.group(2).trim();
                if (epName.isEmpty()) epName = "第" + (episodes.size() + 1) + "集";
                episodes.add(epName + "$" + path);
            }
            if (episodes.isEmpty()) {
                SpiderDebug.log("[SiniTV] detail no episodes id=" + vodId);
                return "{\"list\":[]}";
            }

            JSONObject vod = new JSONObject();
            vod.put("vod_id", vodId);
            vod.put("vod_name", name);
            vod.put("vod_year", year);
            vod.put("vod_play_from", "SiniTV");
            vod.put("vod_play_url", join("#", episodes));
            SpiderDebug.log("[SiniTV] detail id=" + vodId + " name=" + name
                    + " year=" + year + " episodes=" + episodes.size());
            JSONObject result = new JSONObject();
            result.put("list", new JSONArray().put(vod));
            return result.toString();
        } catch (Throwable e) {
            SpiderDebug.log("[SiniTV] detail failed ids=" + ids + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return "{\"list\":[]}";
        }
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            String path = id.startsWith("/") ? id : "/" + id;
            String html = OkHttp.string(HOST + path, headers());
            if (html != null && !html.isEmpty()) {
                Matcher m = PLAYER_URL.matcher(html);
                if (m.find()) {
                    String url = m.group(1).replace("\\/", "/");
                    if (url.startsWith("http")) {
                        JSONObject result = new JSONObject();
                        result.put("parse", 0);
                        result.put("url", url);
                        JSONObject header = new JSONObject();
                        header.put("Referer", HOST + "/");
                        header.put("User-Agent", UA);
                        result.put("header", header);
                        return result.toString();
                    }
                }
            }
            SpiderDebug.log("[SiniTV] player no direct url id=" + id);
        } catch (Throwable e) {
            SpiderDebug.log("[SiniTV] player failed id=" + id + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return "{\"parse\":0,\"url\":\"\"}";
    }

    private static String join(String delimiter, List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(delimiter);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }
}
