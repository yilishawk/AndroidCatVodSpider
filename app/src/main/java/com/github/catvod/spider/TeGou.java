package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 *  特狗影视（com.tbieg.tbg.wjapp）
 *  依赖自有框架：crawler.Spider / crawler.SpiderDebug / net.OkHttp /
 *                bean.Vod / bean.Class / bean.Filter / bean.Result / utils.Util
 * ============================================================================
 *
 *  打包（与工程里其它爬虫一致）：
 *    javac -encoding UTF-8 -source 8 -target 8 \
 *          -bootclasspath %SDK%/platforms/android-34/android.jar \
 *          -cp app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes \
 *          -d out Tgou.java
 *    jar cf tgou.jar -C out .
 *    # 壳子只认 dex 时：
 *    d8 --min-api 21 --output out-dex out\com\github\catvod\spider\*.class
 *    jar cf tgou-dex.jar -C out-dex classes.dex
 *
 *  站点配置：
 *    api = "csp_Tgou"
 *    ext = "154.49.157.141:520|202.189.11.25:520"
 *        （api节点|解析节点；也可写 api=ip:port|res=ip:port|index=/sdcard/...）
 *
 * ---------------------------------------------------------------------------
 *  协议要点（实测 2026-12-13/14）
 *  明文接口（不需要 csrf、不需要登录）：
 *      /tgapp.php/v6/nav           分类 + 类型/地区/年份/语言 筛选项
 *      /tgapp.php/v6/index_video   首页各区块
 *      /tgapp.php/v6/rank_list     排行榜列表
 *      /tgapp.php/v6/rank_video_list?id=  排行榜内容
 *      /tgapp.php/v6/search_hot    热搜
 *  加密接口（hybrid-v1，Java 侧解不开，已排除 11 类离线解密假设）：
 *      /tgapp.php/v6/video?tid=&pg=      分类分页
 *      /tgapp.php/v6/video_detail?id=    详情（真正的播放 token 在里面）
 *  播放地址三段式：
 *      token = tgvr2-<更新日期>/<媒体号>-tg
 *      GET /vr2.php?url=<urlencode(token)>  →  {"code":200,"url":"https://vr2.tegouzj.cloud/hls/<日期>/<媒体号>/play.m3u8"}
 *      播放头：User-Agent: tegou/1.0 + Referer: https://tegouys.com
 *  token 由 App 自己铸一次即可（frida_tools/mint_daemon.py），写进下方 INDEX 或外部
 *  token_index.json（本类启动时自动合并），不用重编 jar。
 *
 *  日期是每部片自己的更新日期，不统一，不能拿 vod_time_add 猜（猜必 404）。
 *  分片 segment_xxxxx.png = "152 字节 PNG 头 + MPEG-TS"，ExoPlayer 系需壳子 proxyLocal 剥头。
 * ============================================================================
 */
public class TeGou extends Spider {

    /* ======================= 节点池（可被 extend 覆盖） ======================= */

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

    /* ======================= token 索引 vod_id -> tgvr2-<日期>/<媒体号>-tg =======================
     * 下面 5 条均为 App 铸出并在 CDN 实测 200；新片靠 mint_daemon.py 写 token_index.json，
     * 本类 init 时自动合并，不需要改代码。
     */
    private static final Map<String, String> INDEX = new HashMap<>();

    static {
        INDEX.put("765573", "tgvr2-20261209/6802563191-tg"); // 银魂剧场版-吉原炎上篇-
        INDEX.put("33519", "tgvr2-20261015/2009234596-tg");  // 希望
        INDEX.put("765288", "tgvr2-20261010/1596722064-tg"); // 火柴盒大电影
        INDEX.put("763779", "tgvr2-20260926/0370858396-tg"); // 大学炸弹客
        INDEX.put("764277", "tgvr2-20260930/0743210897-tg"); // 自动铸取样例
    }

    /* ======================= 运行时状态 ======================= */

    private static String apiHost = "154.49.157.141";
    private static int apiPort = 520;
    private static String resHost = "202.189.11.25";
    private static int resPort = 520;
    private static String indexPath = "/sdcard/TV/tegou/token_index.json";
    private static boolean parsedExtend = false;

    /** 列表接口里见过的条目，详情页用来补名字/海报/简介（详情被加密，拿不到） */
    private static final Map<String, JSONObject> CACHE = new LinkedHashMap<String, JSONObject>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
            return size() > 800;
        }
    };

    /* ======================= init ======================= */

    @Override
    public void init(Context context, String extend) throws Exception {
        super.init(context, extend);
        parsedExtend = false;
        if (extend != null && !extend.trim().isEmpty()) {
            for (String part : extend.split("\\|")) {
                String p = part.trim();
                if (p.isEmpty()) continue;
                if (p.startsWith("index=")) {
                    indexPath = p.substring(6);
                } else if (p.startsWith("res=")) {
                    String hp = p.substring(4);
                    if (hp.contains(":")) {
                        resHost = hp.substring(0, hp.indexOf(':'));
                        resPort = parseInt(hp.substring(hp.indexOf(':') + 1), resPort);
                    }
                } else if (p.startsWith("api=")) {
                    String hp = p.substring(4);
                    if (hp.contains(":")) {
                        apiHost = hp.substring(0, hp.indexOf(':'));
                        apiPort = parseInt(hp.substring(hp.indexOf(':') + 1), apiPort);
                    }
                } else if (p.contains(":") && !p.contains("/")) {
                    // 老写法：第一段 api，第二段 res
                    if (!parsedExtend) {
                        apiHost = p.substring(0, p.indexOf(':'));
                        apiPort = parseInt(p.substring(p.indexOf(':') + 1), apiPort);
                        parsedExtend = true;
                    } else {
                        resHost = p.substring(0, p.indexOf(':'));
                        resPort = parseInt(p.substring(p.indexOf(':') + 1), resPort);
                    }
                }
            }
        }
        loadIndexFile(indexPath);
        SpiderDebug.log("Tgou init api=" + apiHost + ":" + apiPort + " res=" + resHost + ":" + resPort + " tokens=" + INDEX.size());
    }

    /* ======================= 请求（走框架 OkHttp，自带 gzip/连接池） ======================= */

    private static Map<String, String> apiHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "Dart/3.12 (dart:io)");
        h.put("accept", "application/json");
        h.put("x-xht-client", "tgapp-flutter");
        h.put("x-xht-crypto", "hybrid-v1");
        h.put("x-xht-response-mode", "plain");
        h.put("version-number", "4020");
        h.put("versions", "v4.2.0");
        h.put("version", "v4.2.0");
        return h;
    }

    private static JSONObject api(String path) {
        // 先用当前节点，失败再轮一遍节点池，成功即记住
        List<String[]> pool = new ArrayList<>();
        pool.add(new String[]{apiHost, String.valueOf(apiPort)});
        for (String[] n : API_NODES) pool.add(n);
        for (String[] node : pool) {
            try {
                String body = OkHttp.string("http://" + node[0] + ":" + node[1] + path, apiHeaders());
                JSONObject o = parse(body);
                if (o != null) {
                    if (!node[0].equals(apiHost) || parseInt(node[1], apiPort) != apiPort) {
                        apiHost = node[0];
                        apiPort = parseInt(node[1], apiPort);
                        SpiderDebug.log("Tgou 切换 api 节点 " + apiHost + ":" + apiPort);
                    }
                    return o;
                }
            } catch (Throwable e) {
                SpiderDebug.log("Tgou api fail " + node[0] + ":" + node[1] + path + " " + e);
            }
        }
        return null;
    }

    private static Map<String, String> resolveHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "tegou/1.0");
        h.put("referer", "https://tegouys.com");
        return h;
    }

    /** token -> 真实 m3u8（/vr2.php 明文，无需鉴权） */
    private static String resolve(String token) {
        if (token == null || token.trim().isEmpty()) return "";
        List<String[]> pool = new ArrayList<>();
        pool.add(new String[]{resHost, String.valueOf(resPort)});
        for (String[] n : RESOLVE_NODES) pool.add(n);
        for (String[] node : pool) {
            try {
                String q = URLEncoder.encode(token.trim(), "UTF-8");
                String body = OkHttp.string("http://" + node[0] + ":" + node[1] + "/vr2.php?url=" + q, resolveHeaders());
                JSONObject o = parse(body);
                if (o == null) continue;
                String url = o.optString("url", "");
                if (url.startsWith("http")) {
                    if (!node[0].equals(resHost) || parseInt(node[1], resPort) != resPort) {
                        resHost = node[0];
                        resPort = parseInt(node[1], resPort);
                    }
                    return url;
                }
            } catch (Throwable e) {
                SpiderDebug.log("Tgou resolve fail " + node[0] + ":" + node[1] + " " + e);
            }
        }
        return "";
    }

    /* ======================= 索引加载 ======================= */

    private static void loadIndexFile(String path) {
        if (path == null || path.isEmpty()) return;
        String[] candidates = {
                path,
                "/sdcard/TV/tegou/token_index.json",
                "/storage/emulated/0/TV/tegou/token_index.json",
        };
        for (String p : candidates) {
            File f = new File(p);
            if (!f.exists() || !f.isFile()) continue;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                JSONObject o = parse(sb.toString());
                if (o == null) continue;
                Iterator<String> keys = o.keys();
                int add = 0;
                while (keys.hasNext()) {
                    String k = keys.next();
                    String v = o.optString(k, "");
                    if (!k.isEmpty() && v.startsWith("tgvr")) {
                        INDEX.put(k, v);
                        add++;
                    }
                }
                SpiderDebug.log("Tgou 索引合并 " + p + " +" + add + " 共 " + INDEX.size());
            } catch (Throwable e) {
                SpiderDebug.log("Tgou 读索引失败 " + p + " " + e);
            } finally {
                try {
                    if (br != null) br.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /* ======================= 小工具 ======================= */

    private static JSONObject parse(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty() || !(t.startsWith("{") || t.startsWith("["))) return null;
        try {
            return new JSONObject(t);
        } catch (Throwable e) {
            return null;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    /* ======================= 数据整形 ======================= */

    private static Vod toVod(JSONObject src) {
        if (src == null) return null;
        String id = src.optString("vod_id", "");
        if (id.isEmpty() || "0".equals(id)) return null;
        String remark = src.optString("vod_remarks", "");
        if (remark.isEmpty()) remark = src.optString("vod_time_add", "");
        Vod vod = new Vod(id, src.optString("vod_name", ""), src.optString("vod_pic", ""), remark);
        String year = src.optString("vod_year", "");
        if (!year.isEmpty()) vod.setVodYear(year);
        String area = src.optString("vod_area", "");
        if (!area.isEmpty()) vod.setVodArea(area);
        String actor = src.optString("vod_actor", "");
        if (!actor.isEmpty()) vod.setVodActor(actor);
        String director = src.optString("vod_director", "");
        if (!director.isEmpty()) vod.setVodDirector(director);
        String blurb = src.optString("vod_blurb", "");
        if (!blurb.isEmpty()) vod.setVodContent(blurb);
        CACHE.put(id, src);
        return vod;
    }

    private static int addAll(List<Vod> out, JSONArray items) {
        if (items == null) return 0;
        int n = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            Vod v = toVod(it);
            if (v != null) {
                out.add(v);
                n++;
            }
        }
        return n;
    }

    private static List<Vod> homeList() {
        List<Vod> out = new ArrayList<>();
        JSONObject cfg = api("/tgapp.php/v6/index_video");
        if (cfg != null) {
            JSONArray blocks = cfg.optJSONArray("data");
            for (int i = 0; blocks != null && i < blocks.length(); i++) {
                JSONObject b = blocks.optJSONObject(i);
                if (b != null) addAll(out, b.optJSONArray("vlist"));
            }
        }
        JSONObject rank = api("/tgapp.php/v6/rank_video_list?id=1");
        if (rank != null) addAll(out, rank.optJSONArray("data"));
        return out;
    }

    /** 首页原始条目（搜索要在没有 getter 的 Vod 上按名字过滤，只能走原始 JSON） */
    private static List<JSONObject> homeItems() {
        List<JSONObject> out = new ArrayList<>();
        JSONObject cfg = api("/tgapp.php/v6/index_video");
        if (cfg != null) {
            JSONArray blocks = cfg.optJSONArray("data");
            for (int i = 0; blocks != null && i < blocks.length(); i++) {
                JSONObject b = blocks.optJSONObject(i);
                if (b == null) continue;
                JSONArray vl = b.optJSONArray("vlist");
                for (int j = 0; vl != null && j < vl.length(); j++) {
                    JSONObject it = vl.optJSONObject(j);
                    if (it != null && !it.optString("vod_id", "").isEmpty()) out.add(it);
                }
            }
        }
        JSONObject rank = api("/tgapp.php/v6/rank_video_list?id=1");
        if (rank != null && rank.optJSONArray("data") != null) {
            JSONArray arr = rank.optJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && !it.optString("vod_id", "").isEmpty()) out.add(it);
            }
        }
        return out;
    }

    /* ======================= 首页 / 分类 ======================= */

    @Override
    public String homeContent(boolean filter) {
        try {
            List<Class> classes = new ArrayList<>();
            JSONObject filters = new JSONObject();
            JSONObject nav = api("/tgapp.php/v6/nav");
            if (nav != null && nav.optJSONArray("data") != null) {
                JSONArray data = nav.optJSONArray("data");
                for (int i = 0; i < data.length(); i++) {
                    JSONObject one = data.optJSONObject(i);
                    if (one == null) continue;
                    String tid = one.optString("type_id", "");
                    classes.add(new Class(tid, one.optString("type_name", "")));
                    JSONArray fv = filtersOf(one.optJSONObject("type_extend"));
                    if (fv.length() > 0) filters.put(tid, fv);
                }
            }
            JSONObject rank = api("/tgapp.php/v6/rank_list");
            if (rank != null && rank.optJSONArray("data") != null) {
                JSONArray arr = rank.optJSONArray("data");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    classes.add(new Class("rank:" + r.optString("id", "1"), r.optString("name", "排行榜")));
                }
            }
            List<Vod> list = homeList();
            if (!filter || filters.length() == 0) return Result.string(classes, list);
            return Result.string(classes, list, filters);
        } catch (Throwable e) {
            SpiderDebug.log("Tgou homeContent fail " + e);
            return Result.string(new ArrayList<Class>(), new ArrayList<Vod>());
        }
    }

    @Override
    public String homeVideoContent() {
        try {
            return Result.string(homeList());
        } catch (Throwable e) {
            return Result.string(new ArrayList<Vod>());
        }
    }

    /** nav 的 type_extend -> 框架要的 filters JSON（key=type_id，value=[{key,name,value:[{n,v}]}]） */
    private static JSONArray filtersOf(JSONObject ext) throws Exception {
        JSONArray out = new JSONArray();
        if (ext == null) return out;
        String[][] keys = {
                {"class", "类型"},
                {"area", "地区"},
                {"year", "年份"},
                {"lang", "语言"},
        };
        for (String[] kv : keys) {
            String csv = ext.optString(kv[0], "");
            if (csv.isEmpty()) continue;
            JSONObject f = new JSONObject();
            f.put("key", kv[0]);
            f.put("name", kv[1]);
            JSONArray vs = new JSONArray();
            JSONObject all = new JSONObject();
            all.put("n", "全部");
            all.put("v", "");
            vs.put(all);
            for (String s : csv.split(",")) {
                String t = s.trim();
                if (t.isEmpty()) continue;
                JSONObject v = new JSONObject();
                v.put("n", t);
                v.put("v", t);
                vs.put(v);
            }
            f.put("value", vs);
            out.put(f);
        }
        return out;
    }

    /** 全量候选池：首页区块 + 三个榜单（都带 type_id），按 vod_id 去重 */
    private static List<JSONObject> poolItems() {
        List<JSONObject> out = new ArrayList<>();
        Map<String, Boolean> seen = new HashMap<>();
        JSONObject cfg = api("/tgapp.php/v6/index_video");
        if (cfg != null) {
            JSONArray blocks = cfg.optJSONArray("data");
            for (int i = 0; blocks != null && i < blocks.length(); i++) {
                JSONObject b = blocks.optJSONObject(i);
                if (b == null) continue;
                JSONArray vl = b.optJSONArray("vlist");
                for (int j = 0; vl != null && j < vl.length(); j++) {
                    JSONObject it = vl.optJSONObject(j);
                    if (it == null) continue;
                    String id = it.optString("vod_id", "");
                    if (id.isEmpty() || seen.containsKey(id)) continue;
                    seen.put(id, true);
                    out.add(it);
                }
            }
        }
        for (String rid : new String[]{"1", "2", "9"}) {
            JSONObject d = api("/tgapp.php/v6/rank_video_list?id=" + rid);
            if (d == null) continue;
            JSONArray arr = d.optJSONArray("data");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String id = it.optString("vod_id", "");
                if (id.isEmpty() || seen.containsKey(id)) continue;
                seen.put(id, true);
                out.add(it);
            }
        }
        return out;
    }

    private static final int PAGE_SIZE = 40;

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        List<Vod> out = new ArrayList<>();
        try {
            int page = parseInt(pg, 1);
            if (page <= 0) page = 1;
            if (tid != null && tid.startsWith("rank:")) {
                JSONObject d = api("/tgapp.php/v6/rank_video_list?id=" + tid.substring(5));
                if (d != null) {
                    JSONArray arr = d.optJSONArray("data");
                    int from = (page - 1) * PAGE_SIZE;
                    int to = Math.min(arr == null ? 0 : arr.length(), from + PAGE_SIZE);
                    for (int i = from; arr != null && i < to; i++) {
                        Vod v = toVod(arr.optJSONObject(i));
                        if (v != null) out.add(v);
                    }
                    return Result.string(page, page >= 6 ? page : page + 1, PAGE_SIZE, arr == null ? 0 : arr.length(), out);
                }
            } else {
                // 分类分页接口 /v6/video 是 hybrid-v1 加密（Java 解不开），
                // 改用「首页+榜单」池子里同样 type_id 的条目，按页本地切片：
                // 不同分类拿到的内容不同，且能真的翻页。
                List<JSONObject> pool = new ArrayList<>();
                for (JSONObject it : poolItems()) {
                    if (tid != null && tid.equals(it.optString("type_id", ""))) pool.add(it);
                }
                int from = (page - 1) * PAGE_SIZE;
                int to = Math.min(pool.size(), from + PAGE_SIZE);
                for (int i = from; i < to; i++) {
                    Vod v = toVod(pool.get(i));
                    if (v != null) out.add(v);
                }
                return Result.string(page, page >= 6 ? page : page + 1, PAGE_SIZE, pool.size(), out);
            }
            return Result.string(1, 1, PAGE_SIZE, out.size(), out);
        } catch (Throwable e) {
            SpiderDebug.log("Tgou categoryContent fail " + e);
            return Result.string(1, 1, PAGE_SIZE, 0, new ArrayList<Vod>());
        }
    }

    /* ======================= 详情 / 播放 ======================= */

    @Override
    public String detailContent(List<String> ids) {
        String id = (ids == null || ids.isEmpty()) ? "" : ids.get(0);
        try {
            JSONObject cached = CACHE.get(id);
            Vod vod = cached == null ? new Vod(id, "特狗 " + id, "", "") : toVod(cached);
            if (vod == null) vod = new Vod(id, "特狗 " + id, "", "");
            String play = resolve(INDEX.get(id));
            if (!play.isEmpty()) {
                vod.setVodPlayFrom("特狗");
                vod.setVodPlayUrl("正片$" + play);
            } else {
                String content = cached == null ? "" : cached.optString("vod_blurb", "");
                vod.setVodPlayFrom("");
                vod.setVodPlayUrl("");
                vod.setVodContent(content + (content.isEmpty() ? "" : "\n")
                        + "[提示] 该片还没有 token，暂时给不出播放地址。用手机上的特狗点开它、点一次播放，"
                        + "再跑 frida_tools/mint_daemon.py 就会写进 token_index.json，本爬虫下次启动自动读取。");
            }
            List<Vod> list = new ArrayList<>();
            list.add(vod);
            return Result.string(list);
        } catch (Throwable e) {
            SpiderDebug.log("Tgou detailContent fail " + e);
            return Result.string(new ArrayList<Vod>());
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
        } catch (Throwable e) {
            return "";
        }
    }

    /* ======================= 搜索 ======================= */

    @Override
    public String searchContent(String key, boolean quick) {
        List<Vod> out = new ArrayList<>();
        try {
            String k = key == null ? "" : key.trim();
            if (!k.isEmpty()) {
                for (JSONObject it : homeItems()) {
                    String name = it.optString("vod_name", "");
                    if (name.contains(k)) {
                        Vod v = toVod(it);
                        if (v != null) out.add(v);
                    }
                }
            }
            // 服务端 v6/search 没实现（返回 skeleton），本地匹配不到就退热搜
            if (out.isEmpty() && !k.isEmpty()) {
                JSONObject hot = api("/tgapp.php/v6/search_hot");
                if (hot != null && hot.optJSONObject("data") != null) {
                    String keys = hot.optJSONObject("data").optString("keys", "");
                    if (keys.contains(k)) out = homeList();
                }
            }
            return Result.string(out);
        } catch (Throwable e) {
            SpiderDebug.log("Tgou searchContent fail " + e);
            return Result.string(new ArrayList<Vod>());
        }
    }

    /* ======================= 框架钩子 ======================= */

    @Override
    public boolean isVideoFormat(String url) {
        if (url == null) return false;
        return url.contains(".m3u8") || Util.isVideoFormat(url);
    }

    @Override
    public boolean manualVideoCheck() {
        return false;
    }
}
