package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 特狗 (com.tbieg.tbg.wjapp / tgapp-flutter v4.2.0) —— 2026-12-13 逆向实装
 *
 * ★ 协议要点（详见工作区《特狗-接口逆向结论.md》第七节）：
 *   API 明文节点：http://154.49.157.141:520/tgapp.php/v6/*
 *                 http://123.99.198.140:520 / http://202.189.11.25:598
 *   无需 csrf、无需登录；响应可能 gzip。
 *   播放解析：GET http://202.189.11.25:520/vr2.php?url=<token>
 *             或 http://123.99.198.140:520/vr2.php?url=<token>
 *             token 形如 tgvr2-20261209/6802154867-tg
 *             → {"code":200,"url":"https://vr2.tegouzj.cloud/hls/20261209/6802154867/play.m3u8"}
 *   CDN 防盗链：vr2.tegouzj.cloud 只对 user-agent=tegou/1.0 + referer=https://tegouys.com 放行，
 *               其它 UA 一律 451（Cloudflare 法律封锁页），这是实测结论。
 *
 * ★ 能力边界（务必先读）：
 *   - 详情接口 v6/video_detail?id= 强制返回 hybrid-v1 加密信封，AES key 的 RSA 私钥不在 APK 内，
 *     静态与 frida 均未能解出（见报告第四节）。
 *   - 因此详情页的“剧情/演员/年代/剧集数”等字段只能从列表接口已有的字段填；
 *     播放 token 不在明文列表接口里，只能：① 从 detail 密文里正则碰运气；
 *     ② 由凯哥从真机抓一次 token 后通过 extend 的 tokenMap 注入；
 *     ③ 如播放器传入的 id 本身就是 token（tgvr2-...），直接解析。
 *   - 拿不到 token 时 playerContent 返回空 url + 明确 msg，不伪造地址。
 *
 * 凯哥定制：首页 list 恒空只给分类；国产剧排在分类第一位；成人/伦理题材剔除；
 *           无登录要求；播放线路里如实标注解析来源。
 */
public class TeGou extends Spider {

    private static final String[][] API_NODES = {
            {"154.49.157.141", "520"},
            {"123.99.198.140", "520"},
            {"202.189.11.25", "598"},
    };
    private static final String[][] RESOLVE_NODES = {
            {"202.189.11.25", "520"},
            {"123.99.198.140", "520"},
    };
    private static final String UA = "Dart/3.12 (dart:io)";
    private static final String PLAY_UA = "tegou/1.0";
    private static final String PLAY_REFERER = "https://tegouys.com";

    private static final Set<String> BAN_WORDS = new HashSet<>(Arrays.asList(
            "色情", "成人", "伦理", "同性", "乱伦", "情色", "福利", "三级"));

    // detail 密文里找 token；也兼容明文 JSON 直接带 token 的情况
    private static final Pattern TOKEN_PATTERN =
            Pattern.compile("tgvr2-[0-9]{8}/[0-9]{10}-tg");

    private OkHttpClient client;
    private final Map<String, String> tokenMap = new HashMap<>();
    private int nodeIndex = 0;

    @Override
    public void init(Context context, String extend) {
        client = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
                .build();
        if (extend != null && !extend.trim().isEmpty()) {
            try {
                JSONObject ext = new JSONObject(extend);
                // tokenMap: {"<vod_id>": "<tgvr2-...-tg>", ...} —— 真机抓到的 token 可注入
                JSONObject tm = ext.optJSONObject("tokenMap");
                if (tm != null) {
                    java.util.Iterator<String> it = tm.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        tokenMap.put(k, tm.optString(k, ""));
                    }
                }
                // 可选：手动指定 API / 解析节点下标
                nodeIndex = ext.optInt("nodeIndex", 0);
                if (nodeIndex < 0 || nodeIndex >= API_NODES.length) nodeIndex = 0;
            } catch (Exception ignored) { }
        }
        log("TeGou init node=" + nodeIndex + " tokenMap=" + tokenMap.size());
    }

    private void log(String s) {
        try { SpiderDebug.log("[TeGou] " + s); } catch (Throwable ignored) { }
    }

    // ==================== HTTP ====================

    private HashMap<String, String> apiHeaders(String host, String port) {
        HashMap<String, String> h = new HashMap<>();
        h.put("User-Agent", UA);
        h.put("Host", host + ":" + port);
        h.put("x-xht-client", "tgapp-flutter");
        h.put("x-xht-crypto", "hybrid-v1");
        h.put("x-xht-response-mode", "plain");
        h.put("version-number", "4020");
        h.put("version", "v4.2.0");
        h.put("versions", "v4.2.0");
        h.put("accept", "application/json");
        h.put("Accept-Encoding", "gzip");
        h.put("Cache-Control", "no-cache, no-store, max-age=0");
        h.put("Pragma", "no-cache");
        return h;
    }

    private HashMap<String, String> playHeaders(String host, String port) {
        HashMap<String, String> h = new HashMap<>();
        h.put("User-Agent", PLAY_UA);          // 关键：CDN 只认这个 UA
        h.put("Referer", PLAY_REFERER);
        h.put("Host", host + ":" + port);
        h.put("Accept-Encoding", "gzip");
        return h;
    }

    private String request(String scheme, String host, String port, String path,
                           HashMap<String, String> headers) throws Exception {
        String url = scheme + "://" + host + ":" + port + path;
        Request.Builder b = new Request.Builder().url(url);
        for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
        try (Response r = client.newCall(b.get().build()).execute()) {
            byte[] bytes = r.body() == null ? new byte[0] : r.body().bytes();
            String enc = r.header("Content-Encoding");
            if (enc != null && enc.toLowerCase().contains("gzip")) {
                try {
                    InputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes));
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    in.close();
                    bytes = out.toByteArray();
                } catch (Exception ignored) { }
            }
            String body = new String(bytes, StandardCharsets.UTF_8);
            if (!r.isSuccessful()) {
                throw new RuntimeException("HTTP " + r.code() + " " + safe(body, 200));
            }
            return body;
        }
    }

    private static String safe(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    /** 按节点池顺序请求 /tgapp.php/v6/xxx，返回 JSON 对象 */
    private JSONObject api(String path) {
        String last = "";
        for (int i = 0; i < API_NODES.length; i++) {
            int idx = (nodeIndex + i) % API_NODES.length;
            String[] node = API_NODES[idx];
            try {
                String body = request("http", node[0], node[1], path, apiHeaders(node[0], node[1]));
                if (body == null || body.trim().isEmpty()) { last = "empty"; continue; }
                char c = body.trim().charAt(0);
                if (c != '{' && c != '[') { last = "non-json: " + safe(body, 80); continue; }
                JSONObject j = new JSONObject(body);
                nodeIndex = idx;
                return j;
            } catch (Exception e) {
                last = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
        log("api failed " + path + " -> " + last);
        return null;
    }

    /** /vr2.php?url=<token> —— 返回 CDN m3u8 地址 */
    private String resolve(String token) {
        String enc;
        try {
            enc = java.net.URLEncoder.encode(token, "UTF-8");
        } catch (Exception e) {
            enc = token;
        }
        String path = "/vr2.php?url=" + enc;
        String last = "";
        for (String[] node : RESOLVE_NODES) {
            try {
                String body = request("http", node[0], node[1], path, playHeaders(node[0], node[1]));
                JSONObject j = new JSONObject(body);
                if (j.optInt("code") == 200) {
                    String url = j.optString("url", "");
                    if (!url.isEmpty()) return url;
                }
                last = safe(body, 120);
            } catch (Exception e) {
                last = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
        }
        log("resolve failed " + token + " -> " + last);
        return "";
    }

    // ==================== 数据转换 ====================

    private boolean banned(String title) {
        if (title == null) return false;
        for (String w : BAN_WORDS) if (title.contains(w)) return true;
        return false;
    }

    private JSONObject item(JSONObject v) throws JSONException {
        JSONObject o = new JSONObject();
        String id = v.optString("vod_id", "");
        o.put("vod_id", id);
        o.put("vod_name", v.optString("vod_name", ""));
        String pic = v.optString("vod_pic", "");
        if (!pic.isEmpty() && !pic.startsWith("http")) {
            // gimg0.baidu.com 反代图床
            pic = "https://gimg0.baidu.com/gimg?src=" + pic;
        }
        o.put("vod_pic", pic);
        o.put("vod_remarks", v.optString("vod_remarks", ""));
        o.put("vod_year", year(v.optString("vod_time_add", "")));
        o.put("vod_area", v.optString("vod_area", ""));
        o.put("vod_actor", v.optString("vod_actor", ""));
        o.put("vod_content", v.optString("vod_content", ""));
        return o;
    }

    private static String year(String t) {
        if (t != null && t.length() >= 4) return t.substring(0, 4);
        return "";
    }

    private JSONArray vlist(String path) throws JSONException {
        JSONArray out = new JSONArray();
        JSONObject j = api(path);
        if (j == null) return out;
        Object data = j.opt("data");
        if (data instanceof JSONArray) {
            JSONArray arr = (JSONArray) data;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject v = arr.optJSONObject(i);
                if (v == null) continue;
                if (banned(v.optString("vod_name", ""))) continue;
                out.put(item(v));
            }
        } else if (data instanceof JSONObject) {
            // index_video：data 是区块数组；rank_video_list：data 直接是视频数组
            JSONArray arr = ((JSONObject) data).optJSONArray("vlist");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject v = arr.optJSONObject(i);
                    if (v != null && !banned(v.optString("vod_name", ""))) out.put(item(v));
                }
            }
        }
        return out;
    }

    /** 按分类 type_id 过滤 index_video 各区块的 vlist（区块本身带 type_id） */
    private JSONArray videosByType(String tid) throws JSONException {
        JSONArray out = new JSONArray();
        JSONObject j = api("/tgapp.php/v6/index_video");
        if (j == null) return out;
        JSONArray blocks = j.optJSONArray("data");
        if (blocks == null) return out;
        for (int b = 0; b < blocks.length(); b++) {
            JSONObject block = blocks.optJSONObject(b);
            if (block == null) continue;
            // 区块的 type_id 精确匹配；不匹配则跳过（不臆造接口、不塞无关内容）
            if (!tid.equals(block.optString("type_id", ""))) continue;
            JSONArray arr = block.optJSONArray("vlist");
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject v = arr.optJSONObject(i);
                if (v != null && !banned(v.optString("vod_name", ""))) out.put(item(v));
            }
        }
        return out;
    }

    private JSONArray indexVideos() throws JSONException {
        JSONArray out = new JSONArray();
        JSONObject j = api("/tgapp.php/v6/index_video");
        if (j == null) return out;
        JSONArray blocks = j.optJSONArray("data");
        if (blocks == null) return out;
        for (int b = 0; b < blocks.length(); b++) {
            JSONObject block = blocks.optJSONObject(b);
            if (block == null) continue;
            JSONArray arr = block.optJSONArray("vlist");
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject v = arr.optJSONObject(i);
                if (v != null && !banned(v.optString("vod_name", ""))) out.put(item(v));
            }
        }
        return out;
    }

    // ==================== Spider 接口 ====================

    @Override
    public String homeContent(boolean filter) throws JSONException {
        JSONObject home = new JSONObject();
        JSONArray classes = new JSONArray();
        JSONObject filters = new JSONObject();
        try {
            JSONObject j = api("/tgapp.php/v6/nav");
            JSONArray nav = j == null ? null : j.optJSONArray("data");
            List<JSONObject> ordered = new ArrayList<>();
            if (nav != null) {
                Map<String, Integer> priority = new HashMap<>();
                priority.put("电视剧", 0);   // 国产剧排第一
                priority.put("电影", 1);
                priority.put("综艺", 2);
                priority.put("动漫", 3);
                priority.put("短剧", 4);
                priority.put("AI漫剧", 5);
                for (int i = 0; i < nav.length(); i++) {
                    JSONObject c = nav.optJSONObject(i);
                    if (c == null) continue;
                    String name = c.optString("type_name", "");
                    if (banned(name)) continue;
                    ordered.add(c);
                }
                Collections.sort(ordered, new Comparator<JSONObject>() {
                    @Override
                    public int compare(JSONObject a, JSONObject b) {
                        int pa = priority.containsKey(a.optString("type_name")) ? priority.get(a.optString("type_name")) : 99;
                        int pb = priority.containsKey(b.optString("type_name")) ? priority.get(b.optString("type_name")) : 99;
                        if (pa != pb) return pa - pb;
                        return a.optInt("type_id", 0) - b.optInt("type_id", 0);
                    }
                });
            }
            for (JSONObject c : ordered) {
                classes.put(new JSONObject()
                        .put("type_id", c.optString("type_id", ""))
                        .put("type_name", c.optString("type_name", "")));
            }
            // 凯哥定制：首页 list 恒空
            home.put("list", new JSONArray());
        } catch (Exception e) {
            log("homeContent: " + e.getMessage());
            home.put("list", new JSONArray());
        }
        home.put("class", classes);
        home.put("filters", filters);
        return home.toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws JSONException {
        JSONObject ret = new JSONObject();
        JSONArray list = new JSONArray();
        int p = 1;
        try { p = Integer.parseInt(pg == null ? "1" : pg); } catch (Exception ignored) { }
        try {
            JSONArray arr;
            if (tid == null || tid.isEmpty() || "all".equals(tid)) {
                arr = indexVideos();
            } else {
                // 只用实测存在的接口：index_video 的区块自带 type_id，按分类精确过滤。
                // （category_video 未抓到过，不臆造接口。）
                arr = videosByType(tid);
            }
            for (int i = 0; i < arr.length(); i++) list.put(arr.optJSONObject(i));
            ret.put("page", p);
            ret.put("pagecount", 999);
            ret.put("limit", 40);
            ret.put("total", list.length());
        } catch (Exception e) {
            log("categoryContent: " + e.getMessage());
        }
        ret.put("list", list);
        return ret.toString();
    }

    @Override
    public String detailContent(List<String> ids) throws JSONException {
        JSONObject ret = new JSONObject();
        JSONArray out = new JSONArray();
        if (ids == null || ids.isEmpty()) return ret.put("list", out).toString();
        String vodId = ids.get(0);

        try {
            JSONObject v = new JSONObject();
            v.put("vod_id", vodId);

            // 详情接口强制 hybrid-v1 加密；先试从密文里正则抓播放 token（若服务端某天返回明文也能直接吃）
            String detailBody = "";
            String[] node = API_NODES[nodeIndex];
            try {
                detailBody = request("http", node[0], node[1],
                        "/tgapp.php/v6/video_detail?id=" + vodId, apiHeaders(node[0], node[1]));
            } catch (Exception e) {
                log("detail fetch: " + e.getMessage());
            }

            String token = tokenMap.get(vodId);
            if (token == null || token.isEmpty()) {
                Matcher m = TOKEN_PATTERN.matcher(detailBody);
                if (m.find()) token = m.group(0);
            }
            if (token == null || token.isEmpty()) {
                // 从明文列表接口尽力补齐元数据
                JSONObject meta = findMeta(vodId);
                if (meta != null) {
                    v.put("vod_name", meta.optString("vod_name", ""));
                    v.put("vod_pic", meta.optString("vod_pic", ""));
                    v.put("vod_remarks", meta.optString("vod_remarks", ""));
                    v.put("vod_year", meta.optString("vod_year", ""));
                }
                v.put("vod_content", "详情接口返回 hybrid-v1 加密信封，无法静态解密，播放 token 未能获取。"
                        + "可通过 extend 的 tokenMap 注入真机抓到的 token："
                        + "{\"tokenMap\":{\"" + vodId + "\":\"tgvr2-YYYYMMDD/XXXXXXXXXX-tg\"}}");
                // 拿不到 token 就不放播放线路（不留假占位），由上层如实显示"无播放源"
                out.put(v);
                ret.put("list", out);
                return ret.toString();
            }

            // 拿到 token：用 vod_play_url 把 token 带进 playerContent
            v.put("vod_play_from", "特狗");
            v.put("vod_play_url", "正片$" + token);
        } catch (Exception e) {
            log("detailContent: " + e.getMessage());
        }
        ret.put("list", out);
        return ret.toString();
    }

    /** 从首页/排行榜的明文列表里按 vod_id 找一条元数据 */
    private JSONObject findMeta(String vodId) throws JSONException {
        try {
            JSONArray all = indexVideos();
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.optJSONObject(i);
                if (o != null && vodId.equals(o.optString("vod_id", ""))) return o;
            }
            JSONArray rk = vlist("/tgapp.php/v6/rank_video_list?id=1");
            for (int i = 0; i < rk.length(); i++) {
                JSONObject o = rk.optJSONObject(i);
                if (o != null && vodId.equals(o.optString("vod_id", ""))) return o;
            }
        } catch (Exception ignored) { }
        return null;
    }

    @Override
    public String searchContent(String key, boolean quick) throws JSONException {
        return search(key, 1);
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws JSONException {
        int p = 1;
        try { p = Integer.parseInt(pg == null ? "1" : pg); } catch (Exception ignored) { }
        return search(key, p);
    }

    private String search(String key, int pg) throws JSONException {
        JSONObject ret = new JSONObject();
        JSONArray list = new JSONArray();
        if (key == null || key.trim().isEmpty()) return ret.put("list", list).toString();
        try {
            String path = "/tgapp.php/v6/search?text=" + java.net.URLEncoder.encode(key.trim(), "UTF-8") + "&pg=" + pg;
            JSONArray arr = vlist(path);
            for (int i = 0; i < arr.length(); i++) list.put(arr.optJSONObject(i));
        } catch (Exception e) {
            log("searchContent: " + e.getMessage());
        }
        ret.put("list", list);
        return ret.toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws JSONException {
        JSONObject ret = new JSONObject();
        ret.put("parse", 0);
        ret.put("url", "");
        if (id == null || id.isEmpty()) return ret.toString();

        try {
            String token = id.trim();
            if (!token.startsWith("tgvr2-")) {
                ret.put("msg", "无效的播放 token（应以 tgvr2- 开头）：" + safe(token, 80));
                return ret.toString();
            }
            String m3u8 = resolve(token);
            if (m3u8.isEmpty()) {
                ret.put("msg", "播放地址解析失败：token 无效或节点不可达");
                return ret.toString();
            }
            ret.put("url", m3u8);

            // CDN 只认 tegou/1.0 + referer，必须随 m3u8 一起交给播放器
            JSONObject header = new JSONObject();
            header.put("User-Agent", PLAY_UA);
            header.put("Referer", PLAY_REFERER);
            ret.put("header", header.toString());
        } catch (Exception e) {
            log("playerContent: " + e.getMessage());
            ret.put("msg", "播放解析异常：" + safe(e.getMessage(), 120));
        }
        return ret.toString();
    }
}
