package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.net.URL;
import java.net.URLEncoder;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * ============================================================================
 *  特狗影视（com.tbieg.tbg.wjapp）—— 单文件爬虫，可直接打包 jar
 * ============================================================================
 *
 *  依赖(全部由宿主提供，jar 里不用带)：
 *    com.github.catvod.crawler.Spider      —— 框架基类
 *    org.json.*                            —— Android 自带
 *    其余 HTTP/IO 全部用 java.net + java.util.zip 实现，不依赖 OkHttp/gson/SpiderDebug
 *
 *  打包示例：
 *    # 1) 编译（android.jar 换成你自己的 SDK 路径；-cp 指向宿主工程的 classes）
 *    javac -encoding UTF-8 -source 8 -target 8 \
 *          -bootclasspath %SDK%/platforms/android-34/android.jar \
 *          -cp app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes \
 *          -d out Tgou.java
 *    # 2) 打成 jar
 *    jar cf tgou.jar -C out .
 *    # 3) 若壳子要 dex 形式的 jar：
 *    d8 --min-api 21 --output out-dex out\com\github\catvod\spider\*.class
 *    jar cf tgou.jar -C out-dex classes.dex
 *
 *  站点配置：
 *    api = "csp_Tgou"
 *    ext = "154.49.157.141:520|202.189.11.25:520"
 *          （api节点|解析节点；也可以写 api=ip:port|res=ip:port|index=/sdcard/...）
 *
 * ---------------------------------------------------------------------------
 *  接口与播放链路（实测，2026-12-13/14）
 * ---------------------------------------------------------------------------
 *  1. 明文接口（不需要 csrf、不需要登录）：
 *       /tgapp.php/v6/nav                 分类 + 每个分类的类型/地区/年份筛选项
 *       /tgapp.php/v6/index_video         首页各区块影片
 *       /tgapp.php/v6/rank_list           排行榜列表
 *       /tgapp.php/v6/rank_video_list?id= 排行榜内容
 *       /tgapp.php/v6/search_hot          热搜
 *  2. 加密接口（hybrid-v1，Java 侧解不开）：
 *       /tgapp.php/v6/video?tid=&pg=      分类分页
 *       /tgapp.php/v6/video_detail?id=    详情（含播放 token）
 *     信封 = RSA-1024(PKCS1) 包裹的随机 AES-256-GCM 密钥，每次响应都变；
 *     APK 内只有公钥、无业务私钥，实测 11 类离线解密假设全部排除 → 不要试图在 Java 里解。
 *  3. 播放地址 = 三段式：
 *       token  tgvr2-<更新日期>/<媒体号>-tg        （只存在于加密详情里）
 *       /vr2.php?url=<urlencode(token)>            （明文，无需鉴权）
 *         → {"code":200,"url":"https://vr2.tegouzj.cloud/hls/<日期>/<媒体号>/play.m3u8"}
 *     播放头必须带 User-Agent: tegou/1.0 + Referer: https://tegouys.com。
 *  4. token 怎么来：让 App 自己算一次（frida_tools/mint_daemon.py 边看边铸），
 *     结果写进下面的 INDEX 常量，或外部文件 token_index.json（本类会热加载）。
 *
 *  注意：日期是每部片自己的"更新日期"，不是统一的，不能拿 vod_time_add 猜（猜必 404）。
 *  分片 segment_xxxxx.png = "152 字节 PNG 头 + 标准 MPEG-TS"，ExoPlayer 系需要壳子做
 *  proxyLocal 剥头；mpv/ffmpeg 系一般能直接吃。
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

    /* ======================= token 索引 =======================
     * vod_id -> tgvr2-<日期>/<媒体号>-tg
     * 下面 5 条都是 App 铸出来并在 CDN 上实测 200 的；
     * 新片不用改代码：跑 mint_daemon.py，它会写 token_index.json，本类启动时自动合并。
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
    private static boolean inited = false;

    /** 列表接口里见过的条目，详情页用来补名字/海报/简介（详情是加密的，拿不到） */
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
                    // 兼容老写法：第一段 api，第二段 res
                    if (!inited) {
                        apiHost = p.substring(0, p.indexOf(':'));
                        apiPort = parseInt(p.substring(p.indexOf(':') + 1), apiPort);
                        inited = true;
                    } else {
                        resHost = p.substring(0, p.indexOf(':'));
                        resPort = parseInt(p.substring(p.indexOf(':') + 1), resPort);
                    }
                }
            }
        }
        loadIndexFile(indexPath);
        log("Tgou init api=" + apiHost + ":" + apiPort + " res=" + resHost + ":" + resPort + " tokens=" + INDEX.size());
    }

    /* ======================= 极简 HTTP（JDK 自带） ======================= */

    private static Map<String, String> apiHeaders() {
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
        return h;
    }

    private static String httpGet(String url, Map<String, String> headers) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(true);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    try {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    } catch (Throwable ignored) {
                    }
                }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) return "";
            in = conn.getInputStream();
            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase().contains("gzip")) in = new GZIPInputStream(in);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {
            }
            if (conn != null) conn.disconnect();
        }
    }

    /** 依次试节点，返回第一个能解析成 JSON 的响应 */
    private static JSONObject api(String path) {
        String[][] pool = new String[][]{{apiHost, String.valueOf(apiPort)}};
        for (String[] node : pool) {
            String body = httpGet("http://" + node[0] + ":" + node[1] + path, apiHeaders());
            JSONObject o = parse(body);
            if (o != null) return o;
        }
        for (String[] node : API_NODES) {
            String body = httpGet("http://" + node[0] + ":" + node[1] + path, apiHeaders());
            JSONObject o = parse(body);
            if (o != null) {
                apiHost = node[0];
                apiPort = parseInt(node[1], apiPort);
                return o;
            }
        }
        return null;
    }

    /** token -> m3u8 */
    private static String resolve(String token) {
        if (token == null || token.trim().isEmpty()) return "";
        try {
            String q = URLEncoder.encode(token.trim(), "UTF-8");
            String[][] pool = new String[][]{{resHost, String.valueOf(resPort)}};
            for (String[] node : pool) {
                String body = httpGet("http://" + node[0] + ":" + node[1] + "/vr2.php?url=" + q, resolveHeaders());
                String url = urlOf(body);
                if (!url.isEmpty()) return url;
            }
            for (String[] node : RESOLVE_NODES) {
                String body = httpGet("http://" + node[0] + ":" + node[1] + "/vr2.php?url=" + q, resolveHeaders());
                String url = urlOf(body);
                if (!url.isEmpty()) {
                    resHost = node[0];
                    resPort = parseInt(node[1], resPort);
                    return url;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static Map<String, String> resolveHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "tegou/1.0");
        h.put("referer", "https://tegouys.com");
        h.put("accept-encoding", "gzip");
        return h;
    }

    private static String urlOf(String body) {
        JSONObject o = parse(body);
        if (o == null) return "";
        String u = o.optString("url", "");
        return u.startsWith("http") ? u : "";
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
                log("Tgou 索引合并 " + p + " +" + add + " 共 " + INDEX.size());
            } catch (Throwable ignored) {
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

    private static void log(String msg) {
        // 不依赖 SpiderDebug，日志走 stderr（宿主一般会转进自己的日志）
        try {
            System.err.println("[Tgou] " + msg);
        } catch (Throwable ignored) {
        }
    }

    /* ======================= 数据整形 ======================= */

    private static JSONObject item(String id, String name, String pic, String remark,
                                   String year, String area, String actor, String director, String blurb) throws Exception {
        JSONObject v = new JSONObject();
        v.put("vod_id", id);
        v.put("vod_name", name);
        v.put("vod_pic", pic);
        v.put("vod_remarks", remark);
        if (year != null && !year.isEmpty()) v.put("vod_year", year);
        if (area != null && !area.isEmpty()) v.put("vod_area", area);
        if (actor != null && !actor.isEmpty()) v.put("vod_actor", actor);
        if (director != null && !director.isEmpty()) v.put("vod_director", director);
        if (blurb != null && !blurb.isEmpty()) v.put("vod_content", blurb);
        return v;
    }

    private static JSONObject toVod(JSONObject src) throws Exception {
        if (src == null) return null;
        String id = src.optString("vod_id", "");
        if (id.isEmpty() || "0".equals(id)) return null;
        String remark = src.optString("vod_remarks", "");
        if (remark.isEmpty()) remark = src.optString("vod_time_add", "");
        JSONObject v = item(id, src.optString("vod_name", ""), src.optString("vod_pic", ""), remark,
                src.optString("vod_year", ""), src.optString("vod_area", ""),
                src.optString("vod_actor", ""), src.optString("vod_director", ""),
                src.optString("vod_blurb", ""));
        CACHE.put(id, src);
        return v;
    }

    private static int addAll(JSONArray out, JSONArray items) {
        if (items == null) return 0;
        int n = 0;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            try {
                JSONObject v = toVod(it);
                if (v != null) {
                    out.put(v);
                    n++;
                }
            } catch (Exception ignored) {
            }
        }
        return n;
    }

    /* ======================= 首页 / 分类 ======================= */

    private static JSONArray homeList() throws Exception {
        JSONArray out = new JSONArray();
        JSONObject cfg = api("/tgapp.php/v6/index_video");
        if (cfg != null) {
            JSONArray blocks = cfg.optJSONArray("data");
            if (blocks != null) {
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject b = blocks.optJSONObject(i);
                    if (b != null) addAll(out, b.optJSONArray("vlist"));
                }
            }
        }
        JSONObject rank = api("/tgapp.php/v6/rank_video_list?id=1");
        if (rank != null) addAll(out, rank.optJSONArray("data"));
        return out;
    }

    @Override
    public String homeContent(boolean filter) {
        try {
            JSONArray classes = new JSONArray();
            JSONArray vsAll = new JSONArray();
            JSONObject nav = api("/tgapp.php/v6/nav");
            if (nav != null && nav.optJSONArray("data") != null) {
                JSONArray data = nav.optJSONArray("data");
                for (int i = 0; i < data.length(); i++) {
                    JSONObject one = data.optJSONObject(i);
                    if (one == null) continue;
                    JSONObject cls = new JSONObject();
                    cls.put("type_id", one.optString("type_id", ""));
                    cls.put("type_name", one.optString("type_name", ""));
                    classes.put(cls);
                    if (filter) {
                        JSONArray fv = new JSONArray();
                        JSONObject ext = one.optJSONObject("type_extend");
                        if (ext != null) {
                            fv = filtersOf(ext);
                            if (fv.length() > 0) vsAll.put(fv);
                        }
                    }
                }
            }
            JSONObject rank = api("/tgapp.php/v6/rank_list");
            if (rank != null && rank.optJSONArray("data") != null) {
                JSONArray arr = rank.optJSONArray("data");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    if (r == null) continue;
                    JSONObject cls = new JSONObject();
                    cls.put("type_id", "rank:" + r.optString("id", "1"));
                    cls.put("type_name", r.optString("name", "排行榜"));
                    classes.put(cls);
                }
            }

            JSONObject ret = new JSONObject();
            ret.put("class", classes);
            ret.put("list", homeList());
            if (filter) {
                JSONObject fobj = new JSONObject();
                JSONObject nav2 = api("/tgapp.php/v6/nav");
                if (nav2 != null && nav2.optJSONArray("data") != null) {
                    JSONArray data = nav2.optJSONArray("data");
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject one = data.optJSONObject(i);
                        if (one == null) continue;
                        JSONObject ext = one.optJSONObject("type_extend");
                        JSONArray fv = filtersOf(ext);
                        if (fv.length() > 0) fobj.put(one.optString("type_id", ""), fv);
                    }
                }
                ret.put("filters", fobj);
            }
            return ret.toString();
        } catch (Throwable e) {
            log("homeContent fail " + e);
            return "{\"class\":[],\"list\":[]}";
        }
    }

    @Override
    public String homeVideoContent() {
        try {
            JSONObject ret = new JSONObject();
            ret.put("list", homeList());
            return ret.toString();
        } catch (Throwable e) {
            return "{\"list\":[]}";
        }
    }

    private static JSONArray filtersOf(JSONObject ext) throws Exception {
        JSONArray values = new JSONArray();
        if (ext == null) return values;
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
            values.put(f);
        }
        return values;
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        JSONArray out = new JSONArray();
        try {
            int page = parseInt(pg, 1);
            if (page <= 0) page = 1;
            if (tid != null && tid.startsWith("rank:")) {
                JSONObject d = api("/tgapp.php/v6/rank_video_list?id=" + tid.substring(5));
                if (d != null) addAll(out, d.optJSONArray("data"));
            } else {
                JSONObject d = api("/tgapp.php/v6/video?tid=" + tid + "&pg=" + page + "&order=time");
                boolean encrypted = d != null && d.optBoolean("encrypted", false);
                if (d != null && !encrypted) addAll(out, d.optJSONArray("data"));
                if (out.length() == 0 && page == 1) {
                    // 分类分页是 hybrid-v1 加密（Java 解不开）→ 用首页区块兜底，保证有内容可点
                    out = homeList();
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
            log("categoryContent fail " + e);
            return "{\"list\":[]}";
        }
    }

    /* ======================= 详情 / 播放 ======================= */

    @Override
    public String detailContent(List<String> ids) {
        String id = (ids == null || ids.isEmpty()) ? "" : ids.get(0);
        try {
            JSONObject cached = CACHE.get(id);
            JSONObject vod;
            if (cached != null) {
                vod = toVod(cached);
                if (vod == null) vod = item(id, "特狗 " + id, "", "", "", "", "", "", "");
            } else {
                vod = item(id, "特狗 " + id, "", "", "", "", "", "", "");
            }
            String play = resolve(INDEX.get(id));
            if (!play.isEmpty()) {
                vod.put("vod_play_from", "特狗");
                vod.put("vod_play_url", "正片$" + play);
            } else {
                String content = vod.optString("vod_content", "");
                vod.put("vod_play_from", "");
                vod.put("vod_play_url", "");
                vod.put("vod_content", content + (content.isEmpty() ? "" : "\n")
                        + "[提示] 该片还没有 token，暂时给不出播放地址。"
                        + "用手机上的特狗点开它、点一次播放，再跑 frida_tools/mint_daemon.py 就会写进 token_index.json，本爬虫下次启动自动读取。");
            }
            JSONArray list = new JSONArray();
            list.put(vod);
            JSONObject ret = new JSONObject();
            ret.put("list", list);
            return ret.toString();
        } catch (Throwable e) {
            log("detailContent fail " + e);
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
        } catch (Throwable e) {
            return "";
        }
    }

    /* ======================= 搜索 ======================= */

    @Override
    public String searchContent(String key, boolean quick) {
        JSONArray out = new JSONArray();
        try {
            String k = key == null ? "" : key.trim();
            JSONArray home = homeList();
            for (int i = 0; i < home.length(); i++) {
                JSONObject v = home.optJSONObject(i);
                if (v == null) continue;
                if (k.isEmpty()) continue;
                if (v.optString("vod_name", "").contains(k)) {
                    boolean dup = false;
                    for (int j = 0; j < out.length(); j++) {
                        JSONObject o = out.optJSONObject(j);
                        if (o != null && k.equals(o.optString("vod_name", ""))
                                && v.optString("vod_id").equals(o.optString("vod_id"))) dup = true;
                    }
                    if (!dup) out.put(v);
                }
            }
            if (out.length() == 0) {
                // 服务端没有实现 v6/search（返回 skeleton），这里再兜一次：热搜里的片子
                JSONObject hot = api("/tgapp.php/v6/search_hot");
                if (hot != null && hot.optJSONObject("data") != null) {
                    String keys = hot.optJSONObject("data").optString("keys", "");
                    if (!k.isEmpty() && keys.contains(k)) {
                        for (int i = 0; i < home.length(); i++) out.put(home.optJSONObject(i));
                    }
                }
            }
            JSONObject ret = new JSONObject();
            ret.put("list", out);
            return ret.toString();
        } catch (Throwable e) {
            log("searchContent fail " + e);
            return "{\"list\":[]}";
        }
    }

    /* ======================= 框架钩子 ======================= */

    @Override
    public boolean isVideoFormat(String url) {
        return url != null && url.contains(".m3u8");
    }

    @Override
    public boolean manualVideoCheck() {
        return false;
    }
}
