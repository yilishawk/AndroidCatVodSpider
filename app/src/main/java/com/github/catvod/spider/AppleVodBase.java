package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 苹果 CMS (v2.vod/android*) 通用爬虫基类 —— 小苹果影视盒子 JAR 逆向产物。
 *
 * 协议来源：j.haotv.app/jar/hsj9.jar 里的 classes.dex，反编译出 LiteApple.java /
 * Huashijie.java，字符串混淆用 AES-GCM(a2.m259) 与 XOR(a.a) 解出。
 * 全部接口明文 HTTP，无需鉴权/CSRF/Keystore。
 *
 * 接口（相对 base）：
 *   /api.php/v2.main/androidhome                     首页
 *   /api.php/v2.vod/androidtypes                     分类+筛选项
 *   /api.php/v2.vod/androidfilter10086?page=&type=   分类列表
 *   /api.php/v3.vod/androiddetail2?vod_id=           详情（urls[].url 是播放串）
 *   /api.php/v2.vod/androidsearch10086?page=&wd=     搜索
 *
 * 播放地址（源码 m60）：MEDIA + "/" + urls[i].url + ".m3u8"
 *
 * 凯哥定制：首页 list 恒空只给 class；国产剧排第一；成人题材剔除。
 */
public abstract class AppleVodBase extends Spider {

    /** API 根 */
    protected abstract String base();
    /** m3u8 拼接根（形如 http://xxx/m3u8） */
    protected abstract String media();
    /** 线路名 */
    protected abstract String lineName();

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36";

    private static final Set<String> BAN = new HashSet<>();
    static {
        String[] words = {"色情", "成人", "伦理", "同性", "乱伦", "情色", "福利", "三级", "偷拍", "自拍", "诱惑"};
        Collections.addAll(BAN, words);
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        log(lineName() + " init base=" + base());
    }

    protected void log(String s) {
        try { SpiderDebug.log("[" + lineName() + "] " + s); } catch (Throwable ignored) { }
    }

    private static boolean banned(String s) {
        if (s == null) return false;
        for (String w : BAN) if (s.contains(w)) return true;
        return false;
    }

    /** 统一取 JSON；OkHttp.get(url, params, header) */
    private JSONObject get(String path, Map<String, String> params) {
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", UA);
        try {
            OkResult r = OkHttp.get(base() + path, params, h);
            if (r == null || r.getCode() != 200) {
                log("HTTP fail " + path + " code=" + (r == null ? "null" : r.getCode()));
                return null;
            }
            String body = r.getBody();
            if (body == null || body.trim().isEmpty()) return null;
            char c = body.trim().charAt(0);
            if (c != '{' && c != '[') return null;
            return new JSONObject(body);
        } catch (Exception e) {
            log("get " + path + " -> " + e.getMessage());
            return null;
        }
    }

    /** 从响应 data 里取列表（data 可能是数组，或 {list:[...]}） */
    private static JSONArray rows(JSONObject j) {
        if (j == null) return null;
        Object d = j.opt("data");
        if (d instanceof JSONArray) return (JSONArray) d;
        if (d instanceof JSONObject) return ((JSONObject) d).optJSONArray("list");
        return null;
    }

    private static Vod item(JSONObject it) {
        Vod v = new Vod();
        v.setVodId(it.optString("id", ""));
        v.setVodName(it.optString("name", ""));
        v.setVodPic(it.optString("pic", ""));
        v.setVodYear(it.optString("year", ""));
        v.setVodArea(it.optString("area", ""));
        v.setVodActor(it.optString("actor", ""));
        v.setVodDirector(it.optString("director", ""));
        String cls = it.optString("className", "");
        v.setTypeName(cls);
        v.setVodTag(cls);
        String content = it.optString("content", "").replaceAll("<[^>]+>", "").trim();
        v.setVodContent(content);
        v.setVodRemarks(it.optString("updateInfo", it.optString("state", "")));
        return v;
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        List<Class> classes = new ArrayList<>();
        try {
            JSONObject j = get("/api.php/v2.vod/androidtypes", null);
            JSONArray arr = rows(j);
            List<JSONObject> ordered = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject c = arr.optJSONObject(i);
                    if (c == null) continue;
                    String name = c.optString("type_name", "");
                    if (banned(name)) continue;
                    ordered.add(c);
                }
            }
            // 国产剧（连续剧）排第一
            Collections.sort(ordered, new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    boolean ca = a.optString("type_name", "").contains("剧");
                    boolean cb = b.optString("type_name", "").contains("剧");
                    if (ca != cb) return ca ? -1 : 1;
                    return a.optInt("type_id", 0) - b.optInt("type_id", 0);
                }
            });
            for (JSONObject c : ordered) {
                classes.add(new Class(c.optString("type_id", ""), c.optString("type_name", "")));
            }
        } catch (Exception e) {
            log("homeContent: " + e.getMessage());
        }
        log("homeContent: classes=" + classes.size());
        // 必须用 Result + Gson 序列化：手工拼 JSONObject 塞 Class 对象会得到
        // com.github.catvod.bean.Class@xxx，tvbox 解析不到 type_id/type_name -> 分类全空。
        // 凯哥定制：首页 list 恒空（给空 Vod 列表，保证 json 里有 "list":[] 字段）。
        return Result.get().classes(classes).vod(new ArrayList<Vod>()).string();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        int p = 1;
        try { p = Integer.parseInt(pg == null ? "1" : pg); } catch (Exception ignored) { }
        List<Vod> list = new ArrayList<>();
        Map<String, String> params = new HashMap<>();
        params.put("page", String.valueOf(p));
        params.put("type", tid == null ? "" : tid);
        JSONArray arr = rows(get("/api.php/v2.vod/androidfilter10086", params));
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                if (banned(it.optString("name", "") + it.optString("className", ""))) continue;
                list.add(item(it));
            }
        }
        // 服务端 androidfilter 无 total；满 20 条就允许翻下一页
        int count = arr == null ? 0 : arr.length();
        return Result.get().vod(list).page(p, count >= 20 ? p + 1 : p, 20, count).string();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        List<Vod> out = new ArrayList<>();
        if (ids == null || ids.isEmpty()) return Result.get().vod(out).string();
        String id = ids.get(0);
        Map<String, String> params = new HashMap<>();
        params.put("vod_id", id);
        JSONObject j = get("/api.php/v3.vod/androiddetail2", params);
        JSONObject d = j == null ? null : j.optJSONObject("data");
        if (d == null) {
            log("detail empty id=" + id);
            return Result.get().vod(out).string();
        }
        Vod v = item(d);
        v.setVodId(d.optString("id", id));

        // urls[] 里的 url 是 base64 播放串，拼成 m3u8
        List<String> eps = new ArrayList<>();
        JSONArray urls = d.optJSONArray("urls");
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                JSONObject u = urls.optJSONObject(i);
                if (u == null) continue;
                String tok = u.optString("url", "");
                if (tok.isEmpty()) continue;
                String url = tok.startsWith("http") ? tok : media() + "/" + tok + ".m3u8";
                String k = u.optString("key", "");
                String name = k.matches("\\d+") ? "第" + k + "集" : (k.isEmpty() ? "第" + (i + 1) + "集" : k);
                eps.add(name + "$" + url);
            }
        }
        v.setVodPlayFrom(lineName());
        v.setVodPlayUrl(join(eps, "#"));
        out.add(v);
        return Result.get().vod(out).string();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return search(key, 1);
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        int p = 1;
        try { p = Integer.parseInt(pg == null ? "1" : pg); } catch (Exception ignored) { }
        return search(key, p);
    }

    private String search(String key, int p) {
        List<Vod> list = new ArrayList<>();
        if (key == null || key.trim().isEmpty()) return Result.get().vod(list).string();
        Map<String, String> params = new HashMap<>();
        params.put("page", String.valueOf(p));
        params.put("wd", key.trim());
        JSONArray arr = rows(get("/api.php/v2.vod/androidsearch10086", params));
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                if (banned(it.optString("name", "") + it.optString("className", ""))) continue;
                list.add(item(it));
            }
        }
        return Result.get().vod(list).string();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        if (id == null || id.trim().isEmpty()) return Result.error("播放地址为空");
        try {
            return Result.get().url(id.trim()).parse(0).string();
        } catch (Exception e) {
            log("playerContent: " + e.getMessage());
            return Result.error("播放地址异常");
        }
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
