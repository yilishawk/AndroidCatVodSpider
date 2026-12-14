package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.URLEncoder;
import java.security.KeyFactory;
import java.security.spec.RSAPrivateKeySpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 特狗影视（com.tbieg.tbg.wjapp / tgapp_flutter）
 *
 * 协议与加密（已完全破解，见 re_notes/tegou 报告）：
 *   · 业务接口：http://<ip>:<port>/tgapp.php/v6/<name>，明文 HTTP
 *   · 请求 csrf 由内置「服务端公钥」RSA-1024 加密，但服务端根本不校验，可以不带
 *   · 响应若是 hybrid-v1 信封：
 *         encrypted_key = RSA-1024/PKCS1v15(随机 AES-256 key)  ← 用内置「客户端私钥」解
 *         ciphertext    = AES-256-GCM(明文)，tag 16 字节，nonce 12 字节
 *     私钥在 libapp.so 对象池里以 List&lt;int&gt;(635) 混淆存放，还原公式：
 *         der[i] = blob[i] ^ ((i * 31 + 0xA5) &amp; 0xFF)
 *     这里直接内嵌还原后的 n / d（1024 位）。
 *   · 播放：视频详情里的 vod_url_with_player[].url 形如 "1080P$tgvr2-20261209/6802563191-tg"，
 *     按线路的 parse_api（/vr2.php?url= 等）请求即返回明文 JSON {"code":200,"url":"...m3u8"}
 *
 * 站点配置 extend（可空）：
 *   "154.49.157.141:520|202.189.11.25:520"   主节点|备用节点
 */
public class TeGou extends Spider {

    private static final String[] NODES = {
            "154.49.157.141:520",
            "123.99.198.140:520",
            "202.189.11.25:598"
    };

    // ===== 内置客户端 RSA-1024 私钥（从 App 对象池还原，n/d 为 16 进制）=====
    private static final String RSA_N =
            "e4994b5852226c76d757ba5ea1cf9c8635ddb14374df945707dabf5d2ec4383de4396d603875cf477"
                    + "7213c5b64ade46f6b606c00545b8b7e96de91202b3893333cad3a4a507298f23c70b39e7c9be1fe"
                    + "7e891530fc1c16089c02e836a878b7285dacaff6884629630638d248083b1fc4346b3098ef7cf69"
                    + "b867760751593170d";
    private static final String RSA_D =
            "d818f5b9d3430967baa00ae5246fbf56bc1b0b546a6a64af75145bac79e6320887f3a5aabd14d952"
                    + "84925d9d43ea82b4b53bdc3cdf81feb73765c4a93552710ac8085a0bcf0aacb3328231819b38f9c"
                    + "2cee5dcb0084d55fb53d4c44328a62bf55cbcb48a35bc073b07eed25239f1289963f61ecf063ab"
                    + "defa1f5022bcc45373d";

    private String apiHost = NODES[0];
    private String resHost = null;   // 播放解析节点，默认与 apiHost 相同
    private Cipher rsaDec;

    @Override
    public void init(Context context, String extend) throws Exception {
        super.init(context, extend);
        if (extend != null && extend.trim().length() > 0) {
            String[] ps = extend.trim().split("\\|");
            if (ps.length > 0 && ps[0].contains(":")) apiHost = ps[0].trim();
            if (ps.length > 1 && ps[1].contains(":")) resHost = ps[1].trim();
        }
        KeyFactory kf = KeyFactory.getInstance("RSA");
        rsaDec = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsaDec.init(Cipher.DECRYPT_MODE,
                kf.generatePrivate(new RSAPrivateKeySpec(new BigInteger(RSA_N, 16), new BigInteger(RSA_D, 16))));
        SpiderDebug.log("Tgou init api=" + apiHost + " res=" + (resHost == null ? apiHost : resHost));
    }

    /* ======================= 网络层 ======================= */

    private Map<String, String> headers(String host) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "Dart/3.12 (dart:io)");
        h.put("accept", "application/json");
        h.put("x-xht-client", "tgapp-flutter");
        h.put("version-number", "4020");
        h.put("versions", "v4.2.0");
        h.put("version", "v4.2.0");
        h.put("x-xht-crypto", "hybrid-v1");
        h.put("x-xht-response-mode", "plain");
        h.put("host", host);
        return h;
    }

    /** 请求并在需要时解密；失败自动换节点 */
    private JSONObject get(String path) {
        String[] nodes = apiHost == null ? NODES : concat(apiHost, NODES);
        Exception last = null;
        for (String node : nodes) {
            try {
                String url = "http://" + node + path;
                String body = OkHttp.string(url, headers(node));
                if (body == null || body.length() == 0) continue;
                JSONObject json = new JSONObject(body);
                if (json.optBoolean("encrypted")) json = decrypt(json);
                if (json == null) continue;
                return json;
            } catch (Exception e) {
                last = e;
            }
        }
        if (last != null) SpiderDebug.log("Tgou 请求失败 " + path + " : " + last);
        return null;
    }

    private static String[] concat(String first, String[] rest) {
        List<String> all = new ArrayList<>();
        all.add(first);
        for (String r : rest) if (!r.equals(first)) all.add(r);
        return all.toArray(new String[0]);
    }

    /** hybrid-v1 信封 → 明文 JSON */
    private JSONObject decrypt(JSONObject env) {
        try {
            byte[] ek = Util.b64d(env.getString("encrypted_key"));
            byte[] nonce = Util.b64d(env.getString("nonce"));
            byte[] ct = Util.b64d(env.getString("ciphertext"));
            byte[] tag = Util.b64d(env.getString("tag"));
            byte[] aesKey = rsaDec.doFinal(ek);
            byte[] buf = new byte[ct.length + tag.length];
            System.arraycopy(ct, 0, buf, 0, ct.length);
            System.arraycopy(tag, 0, buf, ct.length, tag.length);
            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(aesKey, "AES"),
                    new GCMParameterSpec(128, nonce));
            return new JSONObject(new String(aes.doFinal(buf), "UTF-8"));
        } catch (Exception e) {
            SpiderDebug.log("Tgou 解密失败: " + e);
            return null;
        }
    }

    /* ======================= 首页 ======================= */

    @Override
    public String homeContent(boolean filter) {
        List<Class> classes = new ArrayList<>();
        LinkedHashMap<String, List<Filter>> filters = new LinkedHashMap<>();
        try {
            JSONObject nav = get("/tgapp.php/v6/nav");
            JSONArray arr = nav == null ? null : nav.optJSONArray("data");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    String tid = it.optString("type_id");
                    String name = it.optString("type_name");
                    if (tid.isEmpty()) continue;
                    classes.add(new Class(tid, name));
                    List<Filter> fl = filtersOf(it.optJSONObject("type_extend"));
                    if (fl != null) filters.put(tid, fl);
                }
            }
        } catch (Exception e) {
            SpiderDebug.log("Tgou homeContent: " + e);
        }
        List<Vod> vods = new ArrayList<>();
        try {
            JSONObject home = get("/tgapp.php/v6/index_video");
            JSONArray blocks = home == null ? null : home.optJSONArray("data");
            if (blocks != null) {
                Map<String, Boolean> seen = new HashMap<>();
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject blk = blocks.optJSONObject(i);
                    JSONArray vl = blk == null ? null : blk.optJSONArray("vlist");
                    if (vl == null) continue;
                    for (int j = 0; j < vl.length(); j++) {
                        JSONObject it = vl.optJSONObject(j);
                        String vid = it == null ? "" : it.optString("vod_id");
                        if (vid.isEmpty() || seen.put(vid, true) != null) continue;
                        Vod v = vodOf(it);
                        if (v != null) vods.add(v);
                    }
                }
            }
        } catch (Exception e) {
            SpiderDebug.log("Tgou homeVideo: " + e);
        }
        return Result.string(classes, vods, filters);
    }

    @Override
    public String homeVideoContent() {
        try {
            JSONObject home = get("/tgapp.php/v6/index_video");
            JSONArray blocks = home == null ? null : home.optJSONArray("data");
            List<Vod> vods = new ArrayList<>();
            Map<String, Boolean> seen = new HashMap<>();
            if (blocks != null) {
                for (int i = 0; i < blocks.length(); i++) {
                    JSONArray vl = blocks.optJSONObject(i) == null ? null : blocks.optJSONObject(i).optJSONArray("vlist");
                    if (vl == null) continue;
                    for (int j = 0; j < vl.length(); j++) {
                        JSONObject it = vl.optJSONObject(j);
                        String vid = it == null ? "" : it.optString("vod_id");
                        if (vid.isEmpty() || seen.put(vid, true) != null) continue;
                        Vod v = vodOf(it);
                        if (v != null) vods.add(v);
                    }
                }
            }
            return Result.string(vods);
        } catch (Exception e) {
            SpiderDebug.log("Tgou homeVideoContent: " + e);
            return "";
        }
    }

    private List<Filter> filtersOf(JSONObject ext) {
        if (ext == null) return null;
        List<Filter> out = new ArrayList<>();
        String[][] keys = {{"class", "类型"}, {"area", "地区"}, {"year", "年份"}};
        for (String[] k : keys) {
            String raw = ext.optString(k[0]);
            if (raw == null || raw.isEmpty()) continue;
            List<Filter.Value> vals = new ArrayList<>();
            vals.add(new Filter.Value("全部", ""));
            for (String s : raw.split(",")) {
                s = s.trim();
                if (!s.isEmpty()) vals.add(new Filter.Value(s, s));
            }
            if (vals.size() > 1) out.add(new Filter(k[0], k[1], vals));
        }
        return out.isEmpty() ? null : out;
    }

    /* ======================= 分类 ======================= */

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        try {
            int page = Math.max(1, parseInt(pg, 1));
            StringBuilder sb = new StringBuilder("/tgapp.php/v6/video?tid=").append(URLEncoder.encode(tid, "UTF-8"));
            sb.append("&pg=").append(page);
            String order = "time";
            if (extend != null) {
                if ("score".equals(extend.get("order"))) order = "score";
                appendIf(sb, extend, "class");
                appendIf(sb, extend, "area");
                appendIf(sb, extend, "year");
            }
            sb.append("&order=").append(order);
            JSONObject json = get(sb.toString());
            if (json == null) return Result.string(page, 1, 20, 0, new ArrayList<Vod>());
            JSONArray arr = json.optJSONArray("data");
            List<Vod> vods = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    Vod v = vodOf(arr.optJSONObject(i));
                    if (v != null) vods.add(v);
                }
            }
            int total = json.optInt("total", vods.size());
            int limit = vods.isEmpty() ? 20 : Math.max(1, vods.size());
            int pageCount = total <= 0 ? page : (total + limit - 1) / limit;
            return Result.string(page, pageCount, limit, total, vods);
        } catch (Exception e) {
            SpiderDebug.log("Tgou categoryContent: " + e);
            return "";
        }
    }

    private void appendIf(StringBuilder sb, HashMap<String, String> extend, String key) {
        String v = extend.get(key);
        if (v == null || v.isEmpty()) return;
        try {
            sb.append('&').append(key).append('=').append(URLEncoder.encode(v, "UTF-8"));
        } catch (Exception ignored) {
        }
    }

    /* ======================= 详情 / 播放 ======================= */

    @Override
    public String detailContent(List<String> ids) {
        try {
            String id = ids.get(0);
            JSONObject json = get("/tgapp.php/v6/video_detail?id=" + URLEncoder.encode(id, "UTF-8"));
            if (json == null || json.optInt("code", 0) != 1) return "";
            JSONObject info = json.optJSONObject("data") == null ? null : json.optJSONObject("data").optJSONObject("vod_info");
            if (info == null) return "";

            Vod vod = new Vod();
            vod.setVodId(info.optString("vod_id", id));
            vod.setVodName(info.optString("vod_name"));
            vod.setTypeName("");
            vod.setVodPic(fixPic(info.optString("vod_pic")));
            vod.setVodRemarks(info.optString("vod_remarks"));
            vod.setVodYear(info.optString("vod_year"));
            vod.setVodArea(info.optString("vod_area"));
            vod.setVodActor(info.optString("vod_actor"));
            vod.setVodDirector(info.optString("vod_director"));
            vod.setVodContent(strip(info.optString("vod_blurb")));

            List<String> froms = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            JSONArray lines = info.optJSONArray("vod_url_with_player");
            if (lines != null) {
                // 能直接解析出 m3u8 的线路（/vr2.php、/resolve_play_url.php）排前面
                List<JSONObject> good = new ArrayList<>();
                List<JSONObject> other = new ArrayList<>();
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject ln = lines.optJSONObject(i);
                    if (ln == null) continue;
                    String parseApi = ln.optString("parse_api");
                    if (parseApi.isEmpty()) continue;
                    if (parseApi.contains("/vr2.php") || parseApi.contains("resolve_play_url.php")) good.add(ln);
                    else other.add(ln);
                }
                List<JSONObject> ordered = new ArrayList<>();
                ordered.addAll(good);
                ordered.addAll(other);
                int idx = 0;
                for (JSONObject ln : ordered) {
                    idx++;
                    String parseApi = ln.optString("parse_api");
                    String eps = episodesOf(ln.optString("url"), parseApi);
                    if (eps.isEmpty()) continue;
                    String name = ln.optString("name", "线路" + idx);
                    froms.add(name);
                    urls.add(eps);
                }
            }
            if (!froms.isEmpty()) {
                vod.setVodPlayFrom(join("$$$", froms));
                vod.setVodPlayUrl(join("$$$", urls));
            }
            List<Vod> list = new ArrayList<>();
            list.add(vod);
            return Result.string(list);
        } catch (Exception e) {
            SpiderDebug.log("Tgou detailContent: " + e);
            return "";
        }
    }

    /** "1080P$tgvr2-xxx-tg#第二集$tgvr2-yyy-tg" → "1080P$<parseApi>|<token>#第二集$..." */
    private String episodesOf(String raw, String parseApi) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String one : raw.split("#")) {
            if (one.trim().isEmpty()) continue;
            String label, token;
            int idx = one.indexOf('$');
            if (idx > 0) {
                label = one.substring(0, idx);
                token = one.substring(idx + 1);
            } else {
                label = "正片";
                token = one;
            }
            if (token.isEmpty()) continue;
            if (sb.length() > 0) sb.append('#');
            sb.append(label).append('$').append(parseApi).append('|').append(token);
        }
        return sb.toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            int p = id.lastIndexOf('|');
            if (p <= 0) return "";
            String head = id.substring(0, p);          // 形如 "集数名$http://...?url="
            int d = head.lastIndexOf('$');
            String parseApi = d >= 0 ? head.substring(d + 1) : head;
            String token = id.substring(p + 1);
            String url = parseApi + URLEncoder.encode(token, "UTF-8");
            String body = OkHttp.string(url, resolveHeaders());
            if (body == null) return "";
            String play = resolvedUrl(body);
            if (play.isEmpty()) {
                SpiderDebug.log("Tgou 解析失败 " + flag + " -> " + body.substring(0, Math.min(120, body.length())));
                return "";
            }
            JSONObject ret = new JSONObject();
            ret.put("parse", 0);
            ret.put("jx", 0);
            ret.put("url", play);
            JSONObject header = new JSONObject();
            String lp = play.toLowerCase();
            if (lp.contains("douyinvod") || lp.contains("douyin") || lp.endsWith(".mp4")) {
                // 抖音/BBA 线路的 mp4 有防盗链，必须带抖音 Referer
                header.put("User-Agent", "Mozilla/5.0 (Linux; Android 12)");
                header.put("Referer", "https://www.douyin.com/");
            } else {
                header.put("User-Agent", "tegou/1.0");
                header.put("Referer", "https://tegouys.com");
            }
            ret.put("header", header);
            return ret.toString();
        } catch (Exception e) {
            SpiderDebug.log("Tgou playerContent: " + e);
            return "";
        }
    }

    /**
     * 解析 parse_api 的返回：
     *   · 明文 JSON：{"url":"...m3u8"} / {"code":200,"url":"..."}（9X 线路）
     *   · RSA 密文：base64 文本，按 128 字节分块用内置私钥 RSA/PKCS1v15 解密后拼接（qsvip/BBA/bf/lz）
     * 服务端响应头 X-XHT-Response-Crypto: rsa-pkcs1-v1_5 时就是后者（gzip 已由 OkHttp 透明解压）。
     */
    private String resolvedUrl(String body) {
        if (body == null) return "";
        String t = body.trim();
        if (t.isEmpty()) return "";
        try {
            if (t.charAt(0) == '{') {
                return new JSONObject(t).optString("url", "");
            }
            byte[] ct = decodeB64(t);
            if (ct == null || ct.length == 0) return "";
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            synchronized (this) {
                for (int i = 0; i + 128 <= ct.length; i += 128) {
                    byte[] blk = new byte[128];
                    System.arraycopy(ct, i, blk, 0, 128);
                    bos.write(rsaDec.doFinal(blk));
                }
            }
            String js = new String(bos.toByteArray(), "UTF-8").trim();
            if (js.startsWith("{")) return new JSONObject(js).optString("url", "");
            return js;
        } catch (Exception e) {
            SpiderDebug.log("Tgou resolvedUrl: " + e);
            return "";
        }
    }

    private static byte[] decodeB64(String t) {
        try {
            return android.util.Base64.decode(t, android.util.Base64.DEFAULT);
        } catch (Throwable e) {
            return null;
        }
    }

    private Map<String, String> resolveHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", "tegou/1.0");
        h.put("referer", "https://tegouys.com");
        return h;
    }

    /* ======================= 搜索（服务端无接口，本地检索） ======================= */

    @Override
    public String searchContent(String key, boolean quick) {
        try {
            String kw = key == null ? "" : key.trim().toLowerCase();
            if (kw.isEmpty()) return Result.string(new ArrayList<Vod>());
            List<Vod> out = new ArrayList<>();
            Map<String, Boolean> seen = new HashMap<>();

            // 1) 首页 + 榜单（3 个请求，覆盖热门与最新）
            collectSearch(out, seen, kw, get("/tgapp.php/v6/index_video"), 2);
            collectSearch(out, seen, kw, get("/tgapp.php/v6/rank_video_list?id=1"), 1);
            collectSearch(out, seen, kw, get("/tgapp.php/v6/rank_video_list?id=2"), 1);

            // 2) 分类翻页（服务端没有搜索接口，只能本地扫）
            String[] tids = quick ? new String[]{"1", "2"} : new String[]{"1", "2", "3", "4", "5", "6"};
            int pages = quick ? 1 : 3;
            for (String tid : tids) {
                for (int pg = 1; pg <= pages; pg++) {
                    JSONObject json = get("/tgapp.php/v6/video?tid=" + tid + "&pg=" + pg + "&order=time");
                    if (json == null) break;
                    JSONArray arr = json.optJSONArray("data");
                    if (arr == null || arr.length() == 0) break;
                    collectSearch(out, seen, kw, json, 0);
                    if (out.size() >= 60) break;
                }
                if (out.size() >= 60) break;
            }
            return Result.string(out);
        } catch (Exception e) {
            SpiderDebug.log("Tgou searchContent: " + e);
            return "";
        }
    }

    /** mode: 1=直接数组，2=首页区块(vlist)，0=视频列表(data) */
    private void collectSearch(List<Vod> out, Map<String, Boolean> seen, String kw, JSONObject json, int mode) {
        if (json == null || out.size() >= 60) return;
        try {
            if (mode == 1) {
                collectItems(out, seen, kw, json.optJSONArray("data"));
            } else if (mode == 2) {
                JSONArray blocks = json.optJSONArray("data");
                if (blocks == null) return;
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject blk = blocks.optJSONObject(i);
                    if (blk != null) collectItems(out, seen, kw, blk.optJSONArray("vlist"));
                }
            } else {
                collectItems(out, seen, kw, json.optJSONArray("data"));
            }
        } catch (Exception ignored) {
        }
    }

    private void collectItems(List<Vod> out, Map<String, Boolean> seen, String kw, JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length() && out.size() < 60; i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String vid = it.optString("vod_id");
            String vname = it.optString("vod_name");
            if (vid.isEmpty() || vname.isEmpty()) continue;
            if (!vname.toLowerCase().contains(kw)) continue;
            if (seen.put(vid, true) != null) continue;
            Vod v = vodOf(it);
            if (v != null) out.add(v);
        }
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) {
        return searchContent(key, quick);
    }

    @Override
    public boolean isVideoFormat(String url) {
        return url != null && (url.contains(".m3u8") || url.contains(".mp4"));
    }

    @Override
    public boolean manualVideoCheck() {
        return false;
    }

    /* ======================= 工具 ======================= */

    private Vod vodOf(JSONObject it) {
        if (it == null) return null;
        String id = it.optString("vod_id");
        String name = it.optString("vod_name");
        if (id.isEmpty() || name.isEmpty()) return null;
        Vod v = new Vod();
        v.setVodId(id);
        v.setVodName(name);
        v.setTypeName("");
        v.setVodPic(fixPic(it.optString("vod_pic")));
        v.setVodRemarks(it.optString("vod_remarks"));
        v.setVodYear(it.optString("vod_year"));
        return v;
    }

    private String fixPic(String pic) {
        if (pic == null || pic.isEmpty()) return "";
        // 百度图床链接形如 ...&src=xxx，取 src 后的真实地址更稳定
        int i = pic.indexOf("src=");
        if (pic.contains("baidu.com") && i > 0) return "https://" + pic.substring(i + 4);
        return pic;
    }

    private String strip(String html) {
        if (html == null) return "";
        return html.replaceAll("<[^>]+>", "").replace("&nbsp;", " ").trim();
    }

    private static String join(String sep, List<String> arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(arr.get(i));
        }
        return sb.toString();
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    /** 轻量 base64（url-safe 与标准都兼容，容错缺省 padding） */
    static class Util {

        private static final String STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        private static final String URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

        static byte[] b64d(String s) {
            StringBuilder sb = new StringBuilder();
            for (char c : s.toCharArray()) {
                if (c == '-' || c == '_') sb.append(STD.charAt(URL.indexOf(c)));
                else if (c != '\n' && c != '\r' && c != ' ') sb.append(c);
            }
            while (sb.length() % 4 != 0) sb.append('=');
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int buf = 0, bits = 0;
            for (int i = 0; i < sb.length(); i++) {
                char c = sb.charAt(i);
                if (c == '=') break;
                int v = STD.indexOf(c);
                if (v < 0) continue;
                buf = (buf << 6) | v;
                bits += 6;
                if (bits >= 8) {
                    bits -= 8;
                    out.write((buf >> bits) & 0xFF);
                }
            }
            return out.toByteArray();
        }
    }
}
