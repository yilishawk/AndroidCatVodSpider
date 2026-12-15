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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 热播之家（com.vxhwoi.qij v1.0.5）—— 协议完全复刻版
 *
 * ===== 实测确认的协议（详见 re_notes/rebz/热播之家-API与加密全解.md）=====
 *
 * 1) 所有业务请求：POST https://www.nox220107.cam/api/...
 *    body = {"bundle":"<base64(iv12 ‖ ct ‖ tag16)>"}   // AES-256-GCM(K, 内层JSON)
 *
 *    内层JSON = {"method","path","query","headers","body"}
 *       headers 里必须带 X-App-Package / X-App-Signature / X-App-Version-Code /
 *       X-App-Version-Name / X-Device-Type / X-Device-Model / X-OS-Version
 *
 * 2) HTTP 头：user-agent / x-app-* / x-device-* / x-req-id / x-req-ts /
 *             x-req-trace / x-req-token
 *
 * 3) ★ token 公式（已用 109 个真实样本验证，同一会话内 100% 命中）：
 *       x-req-token = HMAC_SHA256(K, bundle字符串 + x-req-ts + x-req-trace)
 *    x-req-trace = base64(16 字节随机)
 *    x-req-ts    = 毫秒时间戳
 *
 * 4) 响应：{"code":0,"data":{"encrypted":true,"result":"enc:<base64>"}} 
 *    → base64 解码得 iv12 ‖ ct ‖ tag16 → AES-256-GCM(K) 解密
 *    data 里也可能直接是明文对象/数组
 *
 * 5) 详情 data.play_sources[] 即 App 的 7 条线路：
 *    {source_code, source_name, is_disabled, headers, access_level, episodes[{name,url}]}
 *    episodes[].url 是不透明令牌，需 POST /api/videos/parse-url 换取真实地址
 *
 * 6) 错误码：4003=token 校验失败  4004=重放/过期  4005=缺 token
 *
 * ===== 关于密钥 K =====
 * K 由 App 启动时 POST /api/sync/preferences 协商
 *    body = {"data": "<RSA-2048(K)>|<AES-GCM(K, 偏好数据)>"}
 * 该接口不需要 token，K 每隔数分钟轮换一次。
 *
 * 本爬虫从 /sdcard/TV/rebz/keys.json 读取 K：
 *    {"aes":"<64hex 32字节>", "device_id":"...", "captured_at":123}
 * 用配对的 rebz_keys 采集脚本抓一次即可（见 README）。
 * 若 K 过期，接口会返回 4003，此时重抓即可。
 */
public class Rebz extends Spider {

    private static final String HOST = "https://www.nox220107.cam";
    private static final String PKG = "com.vxhwoi.qij";
    private static final String VER_CODE = "105";
    private static final String VER_NAME = "1.0.5";
    private static final String UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1";
    private static final String APP_SIG =
            "42:CE:5A:E1:BF:C7:EE:39:8B:AB:F1:45:3A:10:84:2B:4A:21:B5:BC:77:45:8F:35:59:9B:F0:CA:0F:FF:78:D9";
    private static final String DEVICE_MODEL = "Xiaomi Redmi K30 5G";
    private static final String OS_VER = "12";

    private static final String KEY_FILE = "/sdcard/TV/rebz/keys.json";

    /** 内置 K（从 keys.json 抓一次后粘到这里即可长期离线使用） */
    private static final String BUILTIN_AES = "";
    private static final String BUILTIN_DEVICE_ID = "21333126a21f28f9";

    private final SecureRandom rnd = new SecureRandom();
    private byte[] aesKey;
    private String deviceId = BUILTIN_DEVICE_ID;
    private long keyCapturedAt = 0L;

    @Override
    public void init(Context context, String extend) throws Exception {
        super.init(context, extend);
        if (extend != null && extend.trim().length() > 0) {
            String[] arr = extend.split("\\|");
            if (arr.length >= 1 && arr[0].trim().length() == 64) aesKey = hexToBytes(arr[0].trim());
            if (arr.length >= 2 && arr[1].trim().length() > 0) deviceId = arr[1].trim();
        }
        loadKeys();
        SpiderDebug.log("Rebz init key=" + (aesKey == null ? "MISSING" : bytesToHex(aesKey).substring(0, 12) + "..")
                + " dev=" + deviceId);
    }

    /** 热加载密钥文件；可随时替换，无需重编 jar */
    private void loadKeys() {
        if (aesKey == null && BUILTIN_AES.length() == 64) aesKey = hexToBytes(BUILTIN_AES);
        File f = new File(KEY_FILE);
        if (!f.exists()) return;
        try {
            StringBuilder sb = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            JSONObject o = new JSONObject(sb.toString());
            String k = o.optString("aes", "");
            if (k.length() == 64) aesKey = hexToBytes(k);
            String d = o.optString("device_id", "");
            if (d.length() > 0) deviceId = d;
            keyCapturedAt = o.optLong("captured_at", 0L);
        } catch (Exception e) {
            SpiderDebug.log("Rebz loadKeys: " + e);
        }
    }

    /* ===================== 核心：签名请求 ===================== */

    private JSONObject reqHeaders() throws Exception {
        JSONObject h = new JSONObject();
        h.put("X-App-Package", PKG);
        h.put("X-App-Signature", APP_SIG);
        h.put("X-App-Version-Code", VER_CODE);
        h.put("X-App-Version-Name", VER_NAME);
        h.put("X-Device-Type", "android");
        h.put("X-Device-Model", DEVICE_MODEL);
        h.put("X-OS-Version", OS_VER);
        return h;
    }

    /**
     * 发一个业务请求。
     * @param method 内层 method（GET/POST）
     * @param path   /api/xxx
     * @param query  查询串（不含 ?）
     * @param body   内层 body（字符串，可为空）
     */
    private JSONObject call(String method, String path, String query, String body) throws Exception {
        if (aesKey == null) {
            SpiderDebug.log("Rebz: 缺少密钥 K，请用 rebz_keys 采集并写入 " + KEY_FILE);
            return null;
        }
        JSONObject inner = new JSONObject();
        inner.put("method", method);
        inner.put("path", path);
        inner.put("query", query == null ? "" : query);
        inner.put("headers", reqHeaders());
        inner.put("body", body == null ? "" : body);

        String bundle = gcmEncrypt(aesKey, inner.toString());
        String ts = String.valueOf(System.currentTimeMillis());
        String trace = randomTrace();
        // ★ 已验证：token = HMAC_SHA256(K, bundle + ts + trace)
        String token = hmacHex(aesKey, bundle + ts + trace);

        JSONObject out = new JSONObject();
        out.put("bundle", bundle);

        Map<String, String> h = new LinkedHashMap<>();
        h.put("user-agent", UA);
        h.put("accept", "application/json");
        h.put("accept-encoding", "gzip");
        h.put("content-type", "application/json");
        h.put("x-app-package", PKG);
        h.put("x-app-signature", APP_SIG);
        h.put("x-app-version-code", VER_CODE);
        h.put("x-app-version-name", VER_NAME);
        h.put("x-device-type", "android");
        h.put("x-device-model", DEVICE_MODEL);
        h.put("x-device-id", deviceId);
        h.put("x-os-version", OS_VER);
        h.put("x-req-id", deviceId);
        h.put("x-req-ts", ts);
        h.put("x-req-trace", trace);
        h.put("x-req-token", token);

        String url = HOST + path + (query != null && query.length() > 0 ? "?" + query : "");
        String resp = OkHttp.post(url, out.toString(), h).getBody();
        return parseResp(resp);
    }

    private JSONObject call(String path) throws Exception {
        return call("GET", path, "", "");
    }

    /** 解响应：enc: → GCM 解密；data 直接是对象/数组也能处理 */
    private JSONObject parseResp(String resp) {
        if (resp == null || resp.length() == 0) return null;
        try {
            JSONObject o = new JSONObject(resp);
            Object data = o.opt("data");
            if (data instanceof JSONObject) {
                JSONObject d = (JSONObject) data;
                String r = d.optString("result", "");
                if (r.startsWith("enc:")) {
                    String plain = gcmDecrypt(aesKey, r.substring(4));
                    JSONObject p = new JSONObject(plain);
                    // 把解密结果塞回 data
                    JSONObject fixed = new JSONObject(resp);
                    fixed.put("data", p);
                    return fixed;
                }
            }
            if (data instanceof JSONArray) return o;
            if (o.has("code") && o.optInt("code", -1) != 0) {
                SpiderDebug.log("Rebz code=" + o.optInt("code") + " msg=" + o.optString("msg"));
                if (o.optInt("code") == 4003) {
                    SpiderDebug.log("Rebz: K 已过期，请重新采集 keys.json");
                }
                return null;
            }
            return o;
        } catch (Exception e) {
            SpiderDebug.log("Rebz parseResp: " + e);
            return null;
        }
    }

    /* ===================== Spider 接口 ===================== */

    @Override
    public String homeContent(boolean filter) {
        try {
            JSONObject nav = call("/api/categories");
            JSONArray cls = new JSONArray();
            JSONObject filters = new JSONObject();
            JSONArray cats = nav != null ? nav.optJSONArray("data") : null;
            if (cats != null) {
                for (int i = 0; i < cats.length(); i++) {
                    JSONObject c = cats.optJSONObject(i);
                    if (c == null) continue;
                    String id = c.optString("type_id", c.optString("id", ""));
                    String name = c.optString("type_name", c.optString("name", ""));
                    if (id.length() == 0) continue;
                    JSONObject one = new JSONObject();
                    one.put("type_id", id);
                    one.put("type_name", name);
                    cls.put(one);
                    JSONObject ext = c.optJSONObject("type_extend");
                    if (ext != null) {
                        JSONArray fl = new JSONArray();
                        java.util.Iterator<String> it = ext.keys();
                        while (it.hasNext()) {
                            String key = it.next();
                            String val = ext.optString(key, "");
                            if (val.length() == 0) continue;
                            JSONArray vv = new JSONArray();
                            JSONObject all = new JSONObject();
                            all.put("n", "全部");
                            all.put("v", "");
                            vv.put(all);
                            for (String part : val.split(",")) {
                                if (part.trim().length() == 0) continue;
                                JSONObject v = new JSONObject();
                                v.put("n", part.trim());
                                v.put("v", part.trim());
                                vv.put(v);
                            }
                            JSONObject f1 = new JSONObject();
                            f1.put("key", key);
                            f1.put("name", keyName(key));
                            f1.put("value", vv);
                            fl.put(f1);
                        }
                        if (fl.length() > 0) filters.put(id, fl);
                    }
                }
            }
            JSONArray list = new JSONArray();
            JSONObject home = call("/api/videos?page=1&page_size=12&sort=new");
            JSONArray arr = home != null ? home.optJSONArray("data") : null;
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) list.put(vodOf(arr.optJSONObject(i)));
            }
            JSONObject out = new JSONObject();
            out.put("class", cls);
            out.put("filters", filters);
            out.put("list", list);
            return out.toString();
        } catch (Exception e) {
            SpiderDebug.log("Rebz homeContent: " + e);
            return "";
        }
    }

    @Override
    public String homeVideoContent() {
        try {
            JSONArray list = new JSONArray();
            JSONObject home = call("/api/videos?page=1&page_size=12&sort=new");
            JSONArray arr = home != null ? home.optJSONArray("data") : null;
            if (arr != null) for (int i = 0; i < arr.length(); i++) list.put(vodOf(arr.optJSONObject(i)));
            JSONObject out = new JSONObject();
            out.put("list", list);
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        try {
            int page = 1;
            try {
                page = Integer.parseInt(pg);
            } catch (Exception ignored) {
            }
            StringBuilder q = new StringBuilder();
            q.append("type=").append(URLEncoder.encode(tid, "UTF-8"));
            q.append("&page=").append(page).append("&limit=20");
            if (extend != null) {
                for (Map.Entry<String, String> e : extend.entrySet()) {
                    String v = e.getValue();
                    if (v == null || v.length() == 0 || v.equals("全部")) continue;
                    q.append("&").append(URLEncoder.encode(e.getKey(), "UTF-8"))
                            .append("=").append(URLEncoder.encode(v, "UTF-8"));
                }
            }
            JSONObject r = call("GET", "/api/category", q.toString(), "");
            JSONArray list = new JSONArray();
            Object data = r != null ? r.opt("data") : null;
            JSONArray arr = null;
            if (data instanceof JSONObject) arr = ((JSONObject) data).optJSONArray("list");
            else if (data instanceof JSONArray) arr = (JSONArray) data;
            if (arr != null) for (int i = 0; i < arr.length(); i++) list.put(vodOf(arr.optJSONObject(i)));
            JSONObject out = new JSONObject();
            out.put("page", page);
            out.put("pagecount", arr != null && arr.length() >= 20 ? page + 1 : page);
            out.put("limit", 20);
            out.put("total", 9999);
            out.put("list", list);
            return out.toString();
        } catch (Exception e) {
            SpiderDebug.log("Rebz categoryContent: " + e);
            return "";
        }
    }

    @Override
    public String detailContent(List<String> ids) {
        try {
            String vid = ids.get(0).trim();
            JSONObject r = call("/api/videos/" + URLEncoder.encode(vid, "UTF-8"));
            if (r == null) return "";
            JSONObject info = r.optJSONObject("data");
            if (info == null) return "";

            JSONObject vod = new JSONObject();
            vod.put("vod_id", vid);
            vod.put("vod_name", info.optString("vod_name"));
            vod.put("vod_pic", info.optString("vod_pic", info.optString("image_url")));
            vod.put("vod_remarks", info.optString("vod_remarks"));
            vod.put("vod_year", info.optString("vod_year"));
            vod.put("vod_area", info.optString("vod_area"));
            vod.put("vod_actor", info.optString("vod_actor"));
            vod.put("vod_director", info.optString("vod_director"));
            vod.put("vod_class", info.optString("vod_class"));
            vod.put("type_name", info.optString("type_name"));
            String content = info.optString("vod_content", info.optString("vod_blurb", ""));
            vod.put("vod_content", content);

            List<String> froms = new ArrayList<>();
            List<String> urls = new ArrayList<>();
            JSONArray sources = info.optJSONArray("play_sources");
            if (sources != null) {
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject s = sources.optJSONObject(i);
                    if (s == null) continue;
                    String code = s.optString("source_code", "");
                    String name = s.optString("source_name", code);
                    if (s.optInt("is_disabled", 0) == 1) continue;
                    JSONArray eps = s.optJSONArray("episodes");
                    if (eps == null || eps.length() == 0) continue;
                    StringBuilder sb = new StringBuilder();
                    for (int j = 0; j < eps.length(); j++) {
                        JSONObject ep = eps.optJSONObject(j);
                        if (ep == null) continue;
                        String em = ep.optString("name", "第" + (j + 1) + "集");
                        String eu = ep.optString("url", "");
                        if (eu.length() == 0) continue;
                        if (sb.length() > 0) sb.append('#');
                        sb.append(em).append('$').append(code).append('|').append(eu);
                    }
                    if (sb.length() == 0) continue;
                    froms.add(name);
                    urls.add(sb.toString());
                }
            }
            vod.put("vod_play_from", join("$$$", froms));
            vod.put("vod_play_url", join("$$$", urls));

            JSONArray list = new JSONArray();
            list.put(vod);
            JSONObject out = new JSONObject();
            out.put("list", list);
            return out.toString();
        } catch (Exception e) {
            SpiderDebug.log("Rebz detailContent: " + e);
            return "";
        }
    }

    /** id 形如 "sourceCode|令牌" */
    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            String code = id;
            String token = id;
            int p = id.indexOf('|');
            if (p > 0) {
                code = id.substring(0, p);
                token = id.substring(p + 1);
            }
            JSONObject body = new JSONObject();
            body.put("source_code", code);
            body.put("url", token);
            JSONObject r = call("POST", "/api/videos/parse-url", "", body.toString());
            String play = "";
            String headers = "";
            if (r != null) {
                JSONObject d = r.optJSONObject("data");
                if (d != null) {
                    play = d.optString("url", "");
                    JSONObject hh = d.optJSONObject("headers");
                    if (hh != null) headers = hh.toString();
                }
                if (play.length() == 0) play = r.optString("url", "");
            }
            if (play.length() == 0) {
                SpiderDebug.log("Rebz playerContent: 解析失败 code=" + code);
                return "";
            }
            JSONObject out = new JSONObject();
            out.put("parse", 0);
            out.put("jx", 0);
            out.put("url", play);
            JSONObject header = new JSONObject();
            if (headers.length() > 0 && headers.startsWith("{")) {
                JSONObject hh = new JSONObject(headers);
                java.util.Iterator<String> it = hh.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    header.put(k, hh.optString(k));
                }
            } else {
                header.put("User-Agent", UA);
            }
            out.put("header", header);
            return out.toString();
        } catch (Exception e) {
            SpiderDebug.log("Rebz playerContent: " + e);
            return "";
        }
    }

    @Override
    public String searchContent(String key, boolean quick) {
        try {
            JSONObject body = new JSONObject();
            body.put("keyword", key);
            body.put("page", 1);
            body.put("limit", 20);
            JSONObject r = call("POST", "/api/search", "", body.toString());
            JSONArray list = new JSONArray();
            if (r != null) {
                Object data = r.opt("data");
                JSONArray arr = null;
                if (data instanceof JSONObject) arr = ((JSONObject) data).optJSONArray("list");
                else if (data instanceof JSONArray) arr = (JSONArray) data;
                if (arr != null) for (int i = 0; i < arr.length(); i++) list.put(vodOf(arr.optJSONObject(i)));
            }
            JSONObject out = new JSONObject();
            out.put("list", list);
            return out.toString();
        } catch (Exception e) {
            SpiderDebug.log("Rebz searchContent: " + e);
            return "";
        }
    }

    /* ===================== 工具 ===================== */

    private JSONObject vodOf(JSONObject item) throws Exception {
        JSONObject v = new JSONObject();
        if (item == null) return v;
        v.put("vod_id", item.optString("vod_id", item.optString("id", "")));
        v.put("vod_name", item.optString("vod_name", item.optString("name", "")));
        v.put("vod_pic", item.optString("vod_pic", item.optString("image_url", "")));
        v.put("vod_remarks", item.optString("vod_remarks", ""));
        v.put("vod_year", item.optString("vod_year", ""));
        v.put("type_name", item.optString("type_name", ""));
        return v;
    }

    private static String keyName(String k) {
        if ("class".equals(k)) return "类型";
        if ("area".equals(k)) return "地区";
        if ("year".equals(k)) return "年份";
        if ("lang".equals(k)) return "语言";
        if ("star".equals(k)) return "演员";
        if ("director".equals(k)) return "导演";
        if ("state".equals(k)) return "状态";
        if ("version".equals(k)) return "版本";
        return k;
    }

    private String randomTrace() {
        byte[] b = new byte[16];
        rnd.nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    /** AES-256-GCM：输出 base64(iv12 + ct + tag16) */
    private static String gcmEncrypt(byte[] key, String plain) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    /** AES-256-GCM 解密 base64(iv12 + ct + tag16) */
    private static String gcmDecrypt(byte[] key, String b64) throws Exception {
        byte[] raw = Base64.getDecoder().decode(b64.replaceAll("\\s", ""));
        if (raw.length < 12 + 16) throw new IllegalArgumentException("bad cipher");
        byte[] iv = new byte[12];
        System.arraycopy(raw, 0, iv, 0, 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] pt = c.doFinal(raw, 12, raw.length - 12);
        return new String(pt, StandardCharsets.UTF_8);
    }

    private static String hmacHex(byte[] key, String msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return bytesToHex(mac.doFinal(msg.getBytes(StandardCharsets.UTF_8)));
    }

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static byte[] hexToBytes(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    private static String join(String sep, List<String> arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(arr.get(i));
        }
        return sb.toString();
    }
}
