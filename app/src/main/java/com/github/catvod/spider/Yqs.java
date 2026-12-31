package com.github.catvod.spider;

import android.text.TextUtils;
import android.util.Base64;

import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 一起刷 yqs（yqsb.ejjjaakq.com 等）—— 独立 CatVod/TVBox 蜘蛛
 * -------------------------------------------------------------------------
 * 不依赖 App、不依赖本地代理，Java 侧自带请求签名与响应 AES 解密。
 *
 * 【加密】salt = "kandianying123"
 *   sign = MD5(MD5(request_id + salt) + salt)
 *   公共参数 = app_id=1, device_info=android, uuid, version=2.0.0, request_id, sign
 *   响应 = Base64 -> AES/CBC/PKCS5Padding
 *          key = MD5(salt).hex[0:16], iv = MD5(salt).hex[16:32]
 *
 * 【API（全部 POST JSON）】
 *   api/filter          全量筛选标签
 *   api/init            App 配置、photo_domain
 *   api/vod/search      筛选分页列表（filter_param -> tag.id 字符串 + page_num）
 *   api/classify/view   分类页专题聚合
 *   api/search/search   关键词搜索（keyword + next_value 数字游标）
 *   api/vod/info        详情 + 线路 + 每线 ep_id 列表
 *   api/vod/epDetail    分集清晰度（hd / sd）
 *   api/vod/play_url    真实 m3u8（ep_id + resolution + play_line_id）
 *   api/vod/biz/play_url 备用播放接口（ep_id + resolution）
 *
 * 【定制】首页无推荐流；国产剧排第一并锁 region_val=cn（type_id="2_cn"）；
 *         成人标签（伦理/情色/同性）在筛选项、参数、结果三处过滤；
 *         VIP 线路实测未登录可播，保留不过滤；id<=0 / url 以 browser 开头剔除。
 */
public class Yqs extends Spider {

    /** API 域名池：ellq.glasneh.com 于 2026-12-31 失效，引导域名为当前可用节点 */
    private static final String[] BASES = {
            "https://yqsb.ejjjaakq.com",
            "https://apif.ttassfgz.com",
            "https://ansj.ejjjaakq.com",
            "https://ellq.glasneh.com",
    };
    private static volatile int baseIndex = 0;
    private static final String UA = "okhttp/4.12.0";
    private static final String SALT = "kandianying123";
    private static final String DEVICE_UUID = "2a7bbb00354e2dea";
    private static final String DEFAULT_PHOTO = "https://fmt.fhsafwd.com";

    /** {type_id, 显示名, classify_id, 固定region(空=不限)} */
    private static final String[][] CATES = {
            {"2_cn", "国产剧", "2", "cn"},
            {"2", "电视剧", "2", ""},
            {"1", "电影", "1", ""},
            {"3", "动漫", "3", ""},
            {"6", "短剧", "6", ""},
            {"5", "综艺", "5", ""},
            {"4", "奈飞Netflix", "4", ""},
            {"8", "AI漫剧", "8", ""},
    };

    /** 成人关键词（筛选项 + 标题/标签双过滤） */
    private static final String[] ADULT_WORDS = {
            "同性", "耽美", "情色", "色情", "三级", "成人", "福利片",
            "裸", "淫", "艳照", "春宫", "伦理"
    };

    /** api/filter 中 tags 组的成人标签 id：18 伦理 / 60 情色 / 59 同性 */
    private static final String[] ADULT_TAG_IDS = {"18", "60", "59"};

    private static volatile String photoDomain = DEFAULT_PHOTO;

    // ==================== 基础设施：加解密与请求 ====================

    private static String md5(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            int v = b & 0xff;
            sb.append(Character.forDigit(v >>> 4, 16)).append(Character.forDigit(v & 0x0f, 16));
        }
        return sb.toString();
    }

    private static String sign(String requestId) throws Exception {
        return md5(md5(requestId + SALT) + SALT);
    }

    private static String decrypt(String b64) throws Exception {
        String h = md5(SALT);
        byte[] key = h.substring(0, 16).getBytes("UTF-8");
        byte[] iv = h.substring(16, 32).getBytes("UTF-8");
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] raw = Base64.decode(b64.trim(), Base64.DEFAULT);
        return new String(cipher.doFinal(raw), "UTF-8");
    }

    private static String log(String s) {
        try {
            SpiderDebug.log("[一起刷] " + s);
        } catch (Exception ignored) {
        }
        return s;
    }

    /** 统一 POST：注入公共参数与签名，解密响应体；域名失效时依次切换 */
    private static JSONObject post(String path, JSONObject extra) {
        try {
            String rid = UUID.randomUUID().toString();
            JSONObject body = new JSONObject();
            body.put("app_id", "1");
            body.put("device_info", "android");
            body.put("uuid", DEVICE_UUID);
            body.put("version", "2.0.0");
            body.put("request_id", rid);
            body.put("sign", sign(rid));
            if (extra != null) {
                Iterator<String> it = extra.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    body.put(k, extra.get(k));
                }
            }
            Map<String, String> h = new HashMap<>();
            h.put("Content-Type", "application/json; charset=UTF-8");
            h.put("User-Agent", UA);
            String payload = body.toString();
            int start = baseIndex % BASES.length;
            for (int i = 0; i < BASES.length; i++) {
                int idx = (start + i) % BASES.length;
                try {
                    OkResult r = OkHttp.post(BASES[idx] + "/" + path, payload, h);
                    String enc = r == null ? null : r.getBody();
                    if (TextUtils.isEmpty(enc)) continue;
                    JSONObject resp = new JSONObject(decrypt(enc));
                    if (resp.optInt("code", -1) == 200) {
                        if (idx != baseIndex) {
                            baseIndex = idx;
                            log("切换 API 域名 -> " + BASES[idx]);
                        }
                        return resp;
                    }
                } catch (Exception e) {
                    log("POST " + BASES[idx] + "/" + path + " 异常 " + e.getMessage());
                }
            }
            log("POST " + path + " 全部域名失败");
        } catch (Exception e) {
            log("POST " + path + " 异常 " + e.getMessage());
        }
        return null;
    }

    private static JSONObject data(JSONObject resp) {
        if (resp == null || resp.optInt("code", -1) != 200) return null;
        return resp.optJSONObject("data");
    }

    // ==================== 过滤与工具 ====================

    private static boolean adult(String s) {
        if (TextUtils.isEmpty(s)) return false;
        for (String w : ADULT_WORDS) if (s.contains(w)) return true;
        return false;
    }

    private static boolean adultTag(String id, String name) {
        if (adult(name)) return true;
        for (String a : ADULT_TAG_IDS) if (a.equals(id)) return true;
        return false;
    }

    private static boolean badVod(String id, String url) {
        if (TextUtils.isEmpty(id)) return true;
        try {
            if (Integer.parseInt(id) <= 0) return true;
        } catch (Exception e) {
            return true;
        }
        if (url != null && url.toLowerCase().startsWith("browser")) return true;
        return false;
    }

    private static String img(String u) {
        if (TextUtils.isEmpty(u)) return "";
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        if (u.startsWith("/")) return photoDomain + u;
        return photoDomain + "/" + u;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    private static String pick(HashMap<String, String> m, String k) {
        return pick(m, k, "");
    }

    private static String pick(HashMap<String, String> m, String k, String def) {
        if (m == null) return def;
        String v = m.get(k);
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    /** 拼 CatVod 筛选项 {"key":...,"name":...,"value":[{"n":...,"v":...}]} */
    private static String dimJson(String key, String name, JSONArray tags, String param) {
        StringBuilder sb = new StringBuilder("{\"key\":\"").append(key)
                .append("\",\"name\":\"").append(name).append("\",\"value\":[");
        boolean first = true;
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) {
                JSONObject t = tags.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "");
                String title = t.optString("name", "");
                // 双重过滤：筛选项名称 + 成人 tag id（仅 tags 维度）
                if ("tags".equals(param) && adultTag(id, title)) continue;
                if (adult(title)) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"n\":\"").append(esc(title)).append("\",\"v\":\"").append(esc(id)).append("\"}");
            }
        }
        return sb.append("]}").toString();
    }

    /** 按 api/filter 动态生成全部类别的 filters */
    private String buildFilters() {
        JSONObject d = data(post("api/filter", null));
        JSONArray filters = d == null ? null : d.optJSONArray("filters");
        Map<String, JSONArray> byParam = new HashMap<>();
        if (filters != null) {
            for (int i = 0; i < filters.length(); i++) {
                JSONObject f = filters.optJSONObject(i);
                if (f == null) continue;
                byParam.put(f.optString("filter_param", ""), f.optJSONArray("filter_tag"));
            }
        }
        String[][] dims = {
                {"classify_id", "分类"},
                {"region_val", "地区"},
                {"year", "年份"},
                {"tags", "类型"},
                {"filter_type", "排序"},
        };
        StringBuilder sb = new StringBuilder("{");
        for (int c = 0; c < CATES.length; c++) {
            if (c > 0) sb.append(',');
            sb.append('"').append(CATES[c][0]).append("\":[");
            boolean first = true;
            for (String[] dim : dims) {
                // 国产剧锁大陆，不给地区维度；分类维度用固定分类也不重复给
                if ("2_cn".equals(CATES[c][0]) && ("region_val".equals(dim[0]) || "classify_id".equals(dim[0]))) continue;
                if (!"2_cn".equals(CATES[c][0]) && "classify_id".equals(dim[0])) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(dimJson(dim[1], dim[1], byParam.get(dim[0]), dim[0]));
            }
            sb.append(']');
        }
        return sb.append('}').toString();
    }

    // ==================== 首页（无推荐流） ====================

    @Override
    public String homeContent(boolean filter) throws Exception {
        // 顺带刷新 photo_domain
        JSONObject init = data(post("api/init", null));
        if (init != null) {
            JSONArray domains = init.optJSONArray("photo_domain");
            if (domains != null && domains.length() > 0) {
                String d = domains.optString(0);
                if (!TextUtils.isEmpty(d)) photoDomain = d;
            }
        }
        JSONArray classes = new JSONArray();
        for (String[] c : CATES) {
            classes.put(new JSONObject().put("type_id", c[0]).put("type_name", c[1]));
        }
        StringBuilder sb = new StringBuilder("{\"class\":").append(classes.toString());
        if (filter) sb.append(",\"filters\":").append(buildFilters());
        sb.append(",\"list\":[]}");
        log("homeContent 仅分类，无推荐流");
        return sb.toString();
    }

    // ==================== 列表（分类 / 筛选） ====================

    private Vod item(JSONObject o) {
        Vod v = new Vod();
        String id = String.valueOf(o.optInt("videoid", 0));
        v.setVodId(id);
        v.setVodName(o.optString("title", ""));
        String pic = o.optString("verticalurl", "");
        if (TextUtils.isEmpty(pic)) pic = o.optString("horizontalurl", "");
        v.setVodPic(img(pic));
        v.setVodRemarks(o.optString("remark", ""));
        String mark = o.optString("hdvideomark", "");
        if (!TextUtils.isEmpty(mark)) v.setVodTag(mark);
        return v;
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        int page = 1;
        try {
            page = Integer.parseInt(pg);
        } catch (Exception ignored) {
        }
        String t = tid == null ? "2_cn" : tid;
        String classify = "2", lockRegion = "";
        for (String[] c : CATES) {
            if (c[0].equals(t)) {
                classify = c[2];
                lockRegion = c[3];
                break;
            }
        }
        JSONObject q = new JSONObject();
        q.put("classify_id", classify);
        q.put("page_num", page);
        if (!lockRegion.isEmpty()) {
            q.put("region_val", lockRegion);
        } else {
            String region = pick(extend, "region_val");
            if (!adult(region)) q.put("region_val", region);
        }
        String year = pick(extend, "year");
        if (!year.isEmpty()) q.put("year", year);
        String tags = pick(extend, "tags");
        if (!tags.isEmpty() && !adultTag(tags, "")) q.put("tags", tags);
        q.put("filter_type", pick(extend, "filter_type", "popularity"));

        JSONObject d = data(post("api/vod/search", q));
        List<Vod> vods = new ArrayList<>();
        int total = 0, totalPages = page;
        if (d != null) {
            total = d.optInt("total", 0);
            totalPages = d.optInt("total_pages", page);
            JSONArray arr = d.optJSONArray("video_list");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = String.valueOf(o.optInt("videoid", 0));
                    if (badVod(id, o.optString("url", ""))) continue;
                    if (adult(o.optString("title", "")) || adult(o.optString("remark", ""))) continue;
                    vods.add(item(o));
                }
            }
        }
        log("category tid=" + tid + " pg=" + page + " -> " + vods.size() + "/" + total);
        return Result.get().vod(vods).page(page, totalPages, 15, total).string();
    }

    // ==================== 搜索 ====================

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        int page = 1;
        try {
            page = Integer.parseInt(pg);
        } catch (Exception ignored) {
        }
        JSONObject q = new JSONObject();
        q.put("keyword", key == null ? "" : key);
        if (page > 1) q.put("next_value", String.valueOf((page - 1) * 20));

        JSONObject d = data(post("api/search/search", q));
        List<Vod> vods = new ArrayList<>();
        if (d != null) {
            JSONArray arr = d.optJSONArray("video_list");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = String.valueOf(o.optInt("videoid", 0));
                    if (badVod(id, o.optString("url", ""))) continue;
                    if (adult(o.optString("title", "")) || adult(o.optString("remark", ""))) continue;
                    vods.add(item(o));
                }
            }
        }
        log("search key=" + key + " pg=" + page + " -> " + vods.size());
        return Result.get().vod(vods).string();
    }

    // ==================== 详情 ====================

    @Override
    public String detailContent(List<String> ids) throws Exception {
        if (ids == null || ids.isEmpty()) return Result.error("缺少视频ID");
        String id = ids.get(0);
        int vid;
        try {
            vid = Integer.parseInt(id);
        } catch (Exception e) {
            return Result.error("视频ID格式错误");
        }
        JSONObject q = new JSONObject().put("video_id", vid);
        JSONObject d = data(post("api/vod/info", q));
        Vod vod = new Vod();
        vod.setVodId(id);
        if (d == null) return Result.get().vod(vod).string();

        // 成人标签过滤
        JSONArray tagList = d.optJSONArray("tag_list");
        if (tagList != null) {
            for (int i = 0; i < tagList.length(); i++) {
                JSONObject t = tagList.optJSONObject(i);
                if (t == null) continue;
                if (adultTag(t.optString("tag_id", ""), t.optString("tag_name", ""))) {
                    return Result.error("内容已过滤");
                }
            }
        }

        vod.setVodName(d.optString("video_name", ""));
        String pic = d.optString("vertical_url", "");
        if (TextUtils.isEmpty(pic)) pic = d.optString("horizontal_url", "");
        vod.setVodPic(img(pic));
        vod.setVodYear(String.valueOf(d.optInt("year", 0)));
        vod.setVodArea(d.optString("area_name", ""));
        vod.setVodContent(d.optString("introduction", ""));
        vod.setVodDirector(joinNames(d.optJSONArray("director_list"), "name"));
        vod.setVodActor(joinNames(d.optJSONArray("actor_list"), "name"));
        vod.setVodRemarks(d.optString("update_remark", ""));
        StringBuilder tags = new StringBuilder();
        if (tagList != null) {
            for (int i = 0; i < tagList.length(); i++) {
                JSONObject t = tagList.optJSONObject(i);
                if (t != null && i > 0) tags.append(",");
                if (t != null) tags.append(t.optString("tag_name", ""));
            }
        }
        if (tags.length() > 0) vod.setVodTag(tags.toString());

        JSONArray players = d.optJSONArray("player_list");
        if (players == null || players.length() == 0) return Result.get().vod(vod).string();

        // 取首条可用线路的首集，探测清晰度档位
        int firstEpId = 0;
        for (int i = 0; i < players.length(); i++) {
            JSONObject p = players.optJSONObject(i);
            if (p == null) continue;
            JSONArray eps = p.optJSONArray("ep_list");
            if (eps != null && eps.length() > 0) {
                firstEpId = eps.optJSONObject(0).optInt("ep_id", 0);
                break;
            }
        }
        JSONObject epDetail = firstEpId > 0
                ? data(post("api/vod/epDetail", new JSONObject().put("ep_id", firstEpId))) : null;
        JSONArray resolutions = epDetail == null ? null : epDetail.optJSONArray("ep_detail_list");
        if (resolutions == null || resolutions.length() == 0) {
            resolutions = new JSONArray()
                    .put(new JSONObject().put("resolution", "hd").put("show_name", "超清"))
                    .put(new JSONObject().put("resolution", "sd").put("show_name", "高清"));
        }

        List<String> froms = new ArrayList<>();
        List<String> urlGroups = new ArrayList<>();
        for (int i = 0; i < players.length(); i++) {
            JSONObject p = players.optJSONObject(i);
            if (p == null) continue;
            // VIP 线路（is_vip=1）实测未登录也能返回真实 m3u8，保留
            JSONArray eps = p.optJSONArray("ep_list");
            if (eps == null || eps.length() == 0) continue;
            String lineName = p.optString("player_name", "线路" + (i + 1));
            int playLineId = p.optInt("play_line_id", 0);

            for (int r = 0; r < resolutions.length(); r++) {
                JSONObject res = resolutions.optJSONObject(r);
                if (res == null) continue;
                String resolution = res.optString("resolution", "hd");
                String showName = res.optString("show_name", resolution);
                List<String> one = new ArrayList<>();
                for (int e = 0; e < eps.length(); e++) {
                    JSONObject ep = eps.optJSONObject(e);
                    if (ep == null) continue;
                    int epId = ep.optInt("ep_id", 0);
                    if (epId <= 0) continue;
                    String epName = ep.optString("ep_name", "第" + (e + 1) + "集");
                    one.add(epName + "$" + epId + "|" + resolution + "|" + playLineId);
                }
                if (!one.isEmpty()) {
                    froms.add(lineName + "-" + showName);
                    urlGroups.add(join(one, "#"));
                }
            }
        }
        if (!froms.isEmpty()) {
            vod.setVodPlayFrom(join(froms, "$$$"));
            vod.setVodPlayUrl(join(urlGroups, "$$$"));
        } else {
            log("detail " + id + " 无可用线路");
        }
        log("detail id=" + id + " 线路=" + froms.size());
        return Result.get().vod(vod).string();
    }

    private static String joinNames(JSONArray arr, String key) {
        if (arr == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(o.optString(key, ""));
        }
        return sb.toString();
    }

    // ==================== 播放 ====================

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        if (TextUtils.isEmpty(id)) return Result.error("播放地址为空");
        String[] p = id.split("\\|");
        if (p.length < 3) return Result.error("播放信息不完整");
        int epId;
        int playLineId;
        try {
            epId = Integer.parseInt(p[0]);
            playLineId = Integer.parseInt(p[2]);
        } catch (Exception e) {
            return Result.error("播放参数错误");
        }
        String resolution = p[1];

        JSONObject q = new JSONObject();
        q.put("ep_id", epId);
        q.put("resolution", resolution);
        q.put("play_line_id", playLineId);
        JSONObject d = data(post("api/vod/play_url", q));
        String url = d == null ? "" : d.optString("play_url", "");

        if (TextUtils.isEmpty(url)) {
            JSONObject bq = new JSONObject();
            bq.put("ep_id", epId);
            bq.put("resolution", resolution);
            JSONObject bd = data(post("api/vod/biz/play_url", bq));
            url = bd == null ? "" : bd.optString("play_url", "");
        }
        log("player " + id + " -> " + url);
        if (TextUtils.isEmpty(url)) return Result.error("解析播放地址失败");
        Result res = Result.get().url(url);
        if (url.contains("m3u8")) res.m3u8();
        return res.string();
    }
}
