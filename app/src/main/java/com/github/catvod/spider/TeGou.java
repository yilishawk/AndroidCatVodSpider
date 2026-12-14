package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 特狗影视（com.tbieg.tbg.wjapp）—— v2
 *
 * 与 v1 的区别：播放地址不再靠"猜"，而是走 token 索引。
 *
 * 协议事实（详见 re_notes/tegou/特狗APP协议与加密分析.md）：
 *  1) 列表类接口 /tgapp.php/v6/{nav,index_video,rank_list,rank_video_list,search_hot,app_config}
 *     返回明文 JSON，不需要 csrf，不需要登录。
 *  2) 分类分页 /v6/video 与 详情 /v6/video_detail 返回 hybrid-v1 信封
 *     （RSA-1024 包裹的 AES-256-GCM，每响应随机密钥，APK 内无私钥）→ 服务端不许离线解。
 *  3) 真实可播地址 = /vr2.php?url=tgvr2-<日期>/<媒体号>-tg → {"code":200,"url":"https://vr2.tegouzj.cloud/hls/<日期>/<媒体号>/play.m3u8"}
 *     日期与媒体号只存在于被加密的详情里，所以由 App 自身"铸"出来（frida_tools/mint_cap.py），
 *     写进下面的 TOKEN_INDEX 即可。铸一条就能永久用，脚本可批量补。
 *  4) 播放需要 UA: tegou/1.0 + Referer: https://tegouys.com；分片是 "PNG 头 + MPEG-TS"，
 *     直接用 ffmpeg/mpv 可以按 TS 播，部分播放器需要壳子做 proxyLocal 剥头。
 *
 * extend 格式： "apiIp:port|resolveIp:port"
 *   例： "154.49.157.141:520|202.189.11.25:520"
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
            {"154.49.157.141", "520"},
    };

    /** vod_id → 播放 token。已经用 App 铸出来、并在 CDN 上验证 200 的条目。 */
    private static final Map<String, String> TOKEN_INDEX = new HashMap<>();

    static {
        TOKEN_INDEX.put("765573", "tgvr2-20261209/6802563191-tg"); // 银魂剧场版-吉原炎上篇-
        TOKEN_INDEX.put("33519", "tgvr2-20261015/2009234596-tg");  // 希望
        TOKEN_INDEX.put("765288", "tgvr2-20261010/1596722064-tg"); // 火柴盒大电影
        TOKEN_INDEX.put("763779", "tgvr2-20260926/0370858396-tg"); // 大学炸弹客
        TOKEN_INDEX.put("764277", "tgvr2-20260930/0743210897-tg"); // 由 mint 守护脚本自动铸出
    }

    /** 列表接口里顺带见过的条目，供详情页补名字/海报用 */
    private static final Map<String, JSONObject> VOD_CACHE = new LinkedHashMap<String, JSONObject>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
            return size() > 600;
        }
    };

    private static String API_HOST = "154.49.157.141";
    private static int API_PORT = 520;
    private static String RES_HOST = "202.189.11.25";
    private static int RES_PORT = 520;

    @Override
    public void init(Context context, String extend) throws Exception {
        super.init(context, extend);
        try {
            String[] p = extend.split("\\|");
            if (p.length > 0 && p[0].contains(":")) {
                API_HOST = p[0].split(":")[0];
                API_PORT = Integer.parseInt(p[0].split(":")[1]);
            }
            if (p.length > 1 && p[1].contains(":")) {
                RES_HOST = p[1].split(":")[0];
                RES_PORT = Integer.parseInt(p[1].split(":")[1]);
            }
        } catch (Exception ignored) {
        }
        loadExternalIndex();
        SpiderDebug.log("Tgou v2 api=" + API_HOST + ":" + API_PORT + " resolve=" + RES_HOST + ":" + RES_PORT
                + " tokens=" + TOKEN_INDEX.size());
    }

    /** 额外 token 索引：/sdcard/TV/tegou/token_index.json（mint 守护脚本会持续追加），存在就合并进来 */
    private void loadExternalIndex() {
        String[] paths = {"/sdcard/TV/tegou/token_index.json", "/storage/emulated/0/TV/tegou/token_index.json"};
        for (String path : paths) {
            File f = new File(path);
            if (!f.exists()) continue;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                JSONObject obj = new JSONObject(sb.toString());
                java.util.Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = obj.optString(k, "");
                    if (!v.isEmpty()) TOKEN_INDEX.put(k, v);
                }
                SpiderDebug.log("Tgou 外部索引已合并 " + path + " 共 " + TOKEN_INDEX.size() + " 条");
            } catch (Throwable e) {
                SpiderDebug.log("Tgou 读索引失败 " + path + " " + e);
            } finally {
                try { if (br != null) br.close(); } catch (Exception ignored) {}
            }
        }
    }

    // ---------------- HTTP ----------------

    private Map<String, String> apiHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "Dart/3.12 (dart:io)");
        h.put("accept", "application/json");
        h.put("accept-encoding", "gzip");
        h.put("x-xht-client", "tgapp-flutter");
        h.put("x-xht-crypto", "hybrid-v1");
        h.put("x-xht-response-mode", "plain");
        h.put("version-number", "4020");
        h.put("versions", "v4.2.0");
        h.put("version", "v4.2.0");
        h.put("host", API_HOST + ":" + API_PORT);
        return h;
    }

    private JSONObject getJson(String path) {
        try {
            String url = "http://" + API_HOST + ":" + API_PORT + path;
            String body = OkHttp.string(url, apiHeaders());
            if (body == null || body.isEmpty()) return null;
            return new JSONObject(body);
        } catch (Throwable e) {
            SpiderDebug.log("Tgou get fail " + path + " " + e);
            return null;
        }
    }

    /** /vr2.php 把 token 换成 CDN 上的 m3u8 */
    private String resolveToken(String token) {
        if (token == null || token.isEmpty()) return "";
        for (String[] node : RESOLVE_NODES) {
            try {
                String enc = URLEncoder.encode(token, "UTF-8");
                String url = "http://" + node[0] + ":" + node[1] + "/vr2.php?url=" + enc;
                Map<String, String> h = new LinkedHashMap<>();
                h.put("user-agent", "tegou/1.0");
                h.put("referer", "https://tegouys.com");
                h.put("accept-encoding", "gzip");
                h.put("host", node[0] + ":" + node[1]);
                String body = OkHttp.string(url, h);
                if (body == null || body.isEmpty()) continue;
                JSONObject o = new JSONObject(body);
                String play = o.optString("url", "");
                if (play.startsWith("http")) return play;
            } catch (Throwable e) {
                SpiderDebug.log("Tgou resolve fail " + node[0] + " " + e);
            }
        }
        return "";
    }

    // ---------------- 数据整形 ----------------

    private JSONObject vodOf(JSONObject item) throws Exception {
        JSONObject v = new JSONObject();
        try {
            String id = item.optString("vod_id", "");
            v.put("vod_id", id);
            v.put("vod_name", item.optString("vod_name", ""));
            v.put("vod_pic", item.optString("vod_pic", ""));
            String remarks = item.optString("vod_remarks", "");
            if (remarks.isEmpty()) remarks = item.optString("vod_time_add", "");
            v.put("vod_remarks", remarks);
            String year = item.optString("vod_year", "");
            if (!year.isEmpty()) v.put("vod_year", year);
            String area = item.optString("vod_area", "");
            if (!area.isEmpty()) v.put("vod_area", area);
            String actor = item.optString("vod_actor", "");
            if (!actor.isEmpty()) v.put("vod_actor", actor);
            String director = item.optString("vod_director", "");
            if (!director.isEmpty()) v.put("vod_director", director);
            String blurb = item.optString("vod_blurb", "");
            if (!blurb.isEmpty()) v.put("vod_content", blurb);
            if (!id.isEmpty()) VOD_CACHE.put(id, item);
        } catch (Exception ignored) {
        }
        return v;
    }

    private void addList(JSONArray out, JSONArray items) throws Exception {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null || it.optString("vod_id", "").isEmpty()) continue;
            try {
                out.put(vodOf(it));
            } catch (Exception ignored) {
            }
        }
    }

    private JSONArray filtersOf() throws Exception {
        JSONObject nav = getJson("/tgapp.php/v6/nav");
        JSONArray filters = new JSONArray();
        if (nav == null) return filters;
        JSONArray data = nav.optJSONArray("data");
        if (data == null) return filters;
        for (int i = 0; i < data.length(); i++) {
            JSONObject one = data.optJSONObject(i);
            if (one == null) continue;
            String tid = one.optString("type_id", "");
            JSONObject ext = one.optJSONObject("type_extend");
            JSONArray values = new JSONArray();
            if (ext != null) {
                for (String key : new String[]{"class", "area", "year", "lang"}) {
                    String csv = ext.optString(key, "");
                    if (csv.isEmpty()) continue;
                    JSONObject f = new JSONObject();
                    f.put("key", key);
                    f.put("name", key.equals("class") ? "类型" : key.equals("area") ? "地区" : key.equals("year") ? "年份" : "语言");
                    JSONArray vs = new JSONArray();
                    JSONObject all = new JSONObject();
                    all.put("n", "全部");
                    all.put("v", "");
                    vs.put(all);
                    for (String s : csv.split(",")) {
                        if (s.trim().isEmpty()) continue;
                        JSONObject v = new JSONObject();
                        v.put("n", s.trim());
                        v.put("v", s.trim());
                        vs.put(v);
                    }
                    f.put("value", vs);
                    values.put(f);
                }
            }
            JSONObject wrap = new JSONObject();
            wrap.put("key", tid);
            wrap.put("name", one.optString("type_name", tid));
            wrap.put("value", values);
            filters.put(wrap);
        }
        return filters;
    }

    private JSONArray classesOf(JSONArray filters) throws Exception {
        JSONArray classes = new JSONArray();
        for (int i = 0; i < filters.length(); i++) {
            JSONObject f = filters.optJSONObject(i);
            if (f == null) continue;
            JSONObject cls = new JSONObject();
            try {
                cls.put("type_id", f.optString("key"));
                cls.put("type_name", f.optString("name"));
                classes.put(cls);
            } catch (Exception ignored) {
            }
        }
        // 排行榜做成独立分类
        JSONObject rank = getJson("/tgapp.php/v6/rank_list");
        if (rank != null && rank.optJSONArray("data") != null) {
            JSONArray arr = rank.optJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.optJSONObject(i);
                if (r == null) continue;
                JSONObject cls = new JSONObject();
                try {
                    cls.put("type_id", "rank:" + r.optString("id"));
                    cls.put("type_name", r.optString("name"));
                    classes.put(cls);
                } catch (Exception ignored) {
                }
            }
        }
        return classes;
    }

    private JSONArray homeVideoList() throws Exception {
        JSONArray out = new JSONArray();
        JSONObject cfg = getJson("/tgapp.php/v6/index_video");
        if (cfg != null) {
            JSONArray blocks = cfg.optJSONArray("data");
            if (blocks != null) {
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject b = blocks.optJSONObject(i);
                    if (b == null) continue;
                    addList(out, b.optJSONArray("vlist"));
                }
            }
        }
        JSONObject rank = getJson("/tgapp.php/v6/rank_video_list?id=1");
        if (rank != null) addList(out, rank.optJSONArray("data"));
        return out;
    }

    // ---------------- Spider ----------------

    @Override
    public String homeContent(boolean filter) {
        JSONArray classes = new JSONArray();
        JSONArray filters = new JSONArray();
        try {
            filters = filtersOf();
            classes = classesOf(filters);
            JSONObject ret = new JSONObject();
            ret.put("class", classes);
            ret.put("list", homeVideoList());
            if (filter) {
                JSONObject fobj = new JSONObject();
                for (int i = 0; i < filters.length(); i++) {
                    JSONObject f = filters.optJSONObject(i);
                    if (f == null) continue;
                    fobj.put(f.optString("key"), f.optJSONArray("value"));
                }
                ret.put("filters", fobj);
            }
            return ret.toString();
        } catch (Throwable e) {
            SpiderDebug.log("Tgou home fail " + e);
            return "{}";
        }
    }

    @Override
    public String homeVideoContent() {
        try {
            JSONObject ret = new JSONObject();
            ret.put("list", homeVideoList());
            return ret.toString();
        } catch (Exception e) {
            return "{\"list\":[]}";
        }
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        JSONArray out = new JSONArray();
        try {
            int page = 1;
            try {
                page = Integer.parseInt(pg);
            } catch (Exception ignored) {
            }
            if (tid != null && tid.startsWith("rank:")) {
                JSONObject d = getJson("/tgapp.php/v6/rank_video_list?id=" + tid.substring(5));
                if (d != null) addList(out, d.optJSONArray("data"));
            } else {
                JSONObject d = getJson("/tgapp.php/v6/video?tid=" + tid + "&pg=" + page + "&order=time");
                if (d != null && !d.optBoolean("encrypted", false)) {
                    addList(out, d.optJSONArray("data"));
                } else {
                    // 分类分页是 hybrid-v1 加密，解不了 → 用首页区块兜底（内容相同源）
                    if (page == 1) out = homeVideoList();
                }
            }
            JSONObject ret = new JSONObject();
            ret.put("page", page);
            ret.put("pagecount", page >= 3 ? page : page + 1);
            ret.put("limit", "20");
            ret.put("total", "9999");
            ret.put("list", out);
            return ret.toString();
        } catch (Throwable e) {
            SpiderDebug.log("Tgou cat fail " + e);
            return "{\"list\":[]}";
        }
    }

    @Override
    public String detailContent(List<String> ids) {
        String id = ids.get(0);
        try {
            JSONObject vod = new JSONObject();
            JSONObject cached = VOD_CACHE.get(id);
            vod.put("vod_id", id);
            if (cached != null) {
                JSONObject v = vodOf(cached);
                vod = v;
            } else {
                vod.put("vod_name", "特狗 " + id);
            }
            String token = TOKEN_INDEX.get(id);
            String play = resolveToken(token);
            if (!play.isEmpty()) {
                vod.put("vod_play_from", "特狗");
                vod.put("vod_play_url", "正片$" + play);
            } else {
                vod.put("vod_play_from", "");
                vod.put("vod_play_url", "");
                String content = vod.optString("vod_content", "");
                vod.put("vod_content", content + (content.isEmpty() ? "" : "\n")
                        + "[提示] 该片还没铸 token：在手机上用特狗打开它并点一次播放，再跑 frida_tools/mint_cap.py 即可补进 TOKEN_INDEX。");
            }
            JSONArray list = new JSONArray();
            list.put(vod);
            JSONObject ret = new JSONObject();
            ret.put("list", list);
            return ret.toString();
        } catch (Throwable e) {
            SpiderDebug.log("Tgou detail fail " + e);
            return "{\"list\":[]}";
        }
    }

    @Override
    public String searchContent(String key, boolean quick) {
        JSONArray out = new JSONArray();
        try {
            JSONObject hot = getJson("/tgapp.php/v6/search_hot");
            if (hot != null && hot.optJSONObject("data") != null) {
                addList(out, hot.optJSONObject("data").optJSONArray("list"));
            }
            String k = key == null ? "" : key.trim();
            if (!k.isEmpty()) {
                JSONArray home = homeVideoList();
                for (int i = 0; i < home.length(); i++) {
                    JSONObject v = home.optJSONObject(i);
                    if (v == null) continue;
                    String name = v.optString("vod_name", "");
                    if (name.contains(k)) {
                        boolean dup = false;
                        for (int j = 0; j < out.length(); j++) {
                            if (k.equals(out.optJSONObject(j).optString("vod_id"))) dup = true;
                        }
                        if (!dup) out.put(v);
                    }
                }
            }
            JSONObject ret = new JSONObject();
            ret.put("list", out);
            return ret.toString();
        } catch (Throwable e) {
            return "{\"list\":[]}";
        }
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            JSONObject ret = new JSONObject();
            ret.put("parse", 0);
            ret.put("jx", 0);
            ret.put("url", id);
            JSONObject header = new JSONObject();
            header.put("User-Agent", "tegou/1.0");
            header.put("Referer", "https://tegouys.com");
            ret.put("header", header);
            return ret.toString();
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public boolean isVideoFormat(String url) {
        return url != null && url.contains(".m3u8");
    }

    @Override
    public boolean manualVideoCheck() {
        return false;
    }
}
