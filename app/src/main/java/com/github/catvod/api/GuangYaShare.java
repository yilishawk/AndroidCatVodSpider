package com.github.catvod.api;

import android.text.TextUtils;

import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Notify;
import com.github.catvod.utils.Util;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 光鸭云盘分享解析（免转存直链）。
 * 接口思路：api.guangyapan.com/userres/v1 下 get_share_access_token 换分享令牌，
 * get_share_page_files_list 列目录，get_share_download_url 直接取直链，不转存。
 * 受限分享（业务码 207）需登录：带账号 token 重试，仍失败则提示。
 */
public class GuangYaShare {

    private static final String API = "https://api.guangyapan.com/userres/v1";
    public static final String regex = "(https?://(?:www\\.)?guangyapan\\.com/s/[^\"\\s]+)";
    private static final String DID = UUID.randomUUID().toString().replace("-", "");

    private GuangYaShare() {
    }

    private static class Loader {
        static volatile GuangYaShare INSTANCE = new GuangYaShare();
    }

    public static GuangYaShare get() {
        return Loader.INSTANCE;
    }

    private Map<String, String> headers(boolean withAccount) {
        Map<String, String> h = new HashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", "application/json");
        h.put("did", DID);
        h.put("dt", "4");
        h.put("traceparent", "00-" + UUID.randomUUID().toString().replace("-", "") + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) + "-01");
        h.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        if (withAccount) {
            String token = GuangYaApi.get().getToken();
            if (!TextUtils.isEmpty(token)) h.put("Authorization", "Bearer " + token);
        }
        return h;
    }

    private JsonObject post(String path, JsonObject body, boolean withAccount) {
        return Json.safeObject(OkHttp.post(API + path, body.toString(), headers(withAccount)).getBody());
    }

    private static JsonObject dataOf(JsonObject json) {
        if (json != null && json.has("data") && json.get("data").isJsonObject()) return json.getAsJsonObject("data");
        return null;
    }

    private static String str(JsonObject o, String... keys) {
        if (o == null) return "";
        for (String k : keys) if (o.has(k) && o.get(k).isJsonPrimitive()) {
            String v = o.get(k).getAsString();
            if (!TextUtils.isEmpty(v)) return v;
        }
        return "";
    }

    /** 解析分享链接：返回 [shareId, code] */
    public static String[] parseShare(String url) {
        Matcher m = Pattern.compile("guangyapan\\.com/s/([A-Za-z0-9_-]+)").matcher(url);
        if (!m.find()) return null;
        String code = "";
        Matcher p = Pattern.compile("[?&](?:pwd|code|password)=([A-Za-z0-9]+)").matcher(url);
        if (p.find()) code = p.group(1);
        return new String[]{m.group(1), code};
    }

    private String shareToken(String shareId, String code) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("shareId", shareId);
        body.addProperty("code", code == null ? "" : code);
        JsonObject json = post("/get_share_access_token", body, false);
        JsonObject data = dataOf(json);
        String token = str(data, "accessToken", "access_token");
        if (TextUtils.isEmpty(token)) {
            String msg = str(json, "msg", "message");
            throw new Exception("光鸭解析失败：" + (TextUtils.isEmpty(msg) ? "分享失效或提取码错误" : msg));
        }
        return token;
    }

    public Vod getVod(String shareUrl) throws Exception {
        String[] share = parseShare(shareUrl);
        if (share == null) throw new Exception("光鸭分享链接无法识别");
        String token = shareToken(share[0], share[1]);
        List<String> urls = new ArrayList<>();
        collect(token, "", 0, urls, share);
        Vod vod = new Vod();
        vod.setVodId(shareUrl);
        vod.setVodName("光鸭云盘");
        vod.setVodPic("");
        vod.setVodPlayFrom("光鸭原画");
        vod.setVodPlayUrl(TextUtils.join("#", urls));
        return vod;
    }

    private void collect(String token, String parentId, int depth, List<String> urls, String[] share) {
        if (depth > 5) return;
        String cursor = null;
        while (true) {
            JsonObject body = new JsonObject();
            body.addProperty("parentId", parentId);
            body.addProperty("pageSize", 100);
            body.addProperty("orderBy", 0);
            body.addProperty("sortType", 0);
            body.addProperty("accessToken", token);
            if (!TextUtils.isEmpty(cursor)) {
                try {
                    body.addProperty("cursor", Long.parseLong(cursor));
                } catch (NumberFormatException e) {
                    body.addProperty("cursor", cursor);
                }
            }
            JsonObject data = dataOf(post("/get_share_page_files_list", body, false));
            if (data == null) return;
            JsonArray list = null;
            for (String k : new String[]{"list", "files", "fileList", "items"}) {
                if (data.has(k) && data.get(k).isJsonArray()) {
                    list = data.getAsJsonArray(k);
                    break;
                }
            }
            if (list == null) return;
            for (JsonElement e : list) {
                if (!e.isJsonObject()) continue;
                JsonObject item = e.getAsJsonObject();
                String id = str(item, "fileId", "id", "fid");
                String name = str(item, "fileName", "name", "fname");
                boolean dir = (item.has("isDir") && item.get("isDir").getAsBoolean())
                        || (item.has("dir") && item.get("dir").getAsBoolean())
                        || "folder".equalsIgnoreCase(str(item, "type", "fileType"));
                if (TextUtils.isEmpty(id)) continue;
                if (dir) collect(token, id, depth + 1, urls, share);
                else if (Util.isVideoFormat(name)) {
                    urls.add(name.replace("#", " ").replace("$", " ") + "$" + share[0] + "++" + share[1] + "++" + id);
                }
            }
            String next = str(data, "cursor");
            boolean hasMore;
            if (data.has("hasMore")) hasMore = data.get("hasMore").getAsBoolean();
            else if (data.has("total")) {
                long total = data.get("total").getAsLong();
                long offset;
                try {
                    offset = TextUtils.isEmpty(next) ? list.size() : Long.parseLong(next);
                } catch (NumberFormatException ex) {
                    offset = list.size();
                }
                hasMore = total > 0 && offset < total;
            } else hasMore = list.size() >= 100 && !TextUtils.isEmpty(next);
            if (!hasMore || TextUtils.isEmpty(next)) break;
            cursor = next;
        }
    }

    /** 免转存取直链：get_share_download_url；207 受限时带账号 token 重试。 */
    public String playerContent(String[] split) throws Exception {
        String shareId = split[0], code = split.length > 1 ? split[1] : "", fileId = split.length > 2 ? split[2] : "";
        String token = shareToken(shareId, code);
        String url = downloadUrl(token, fileId, false);
        if (TextUtils.isEmpty(url)) url = downloadUrl(token, fileId, true);
        if (TextUtils.isEmpty(url)) {
            Notify.show(GuangYaApi.get().isLoggedIn() ? "光鸭取链失败：分享受限或已失效" : "光鸭取链失败：请先在 Cookie设置 扫码登录光鸭");
            return Result.error("光鸭取链失败");
        }
        Map<String, String> header = new HashMap<>();
        header.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        header.put("Referer", "https://www.guangyapan.com/");
        return Result.get().url(url).header(header).string();
    }

    private String downloadUrl(String token, String fileId, boolean withAccount) {
        JsonObject body = new JsonObject();
        body.addProperty("fileId", fileId);
        body.addProperty("accessToken", token);
        JsonObject json = post("/get_share_download_url", body, withAccount);
        SpiderDebug.log("光鸭 download code=" + str(json, "code") + " account=" + withAccount);
        if ("207".equals(str(json, "code"))) return "";
        JsonObject data = dataOf(json);
        return str(data, "signedURL", "signedUrl", "downloadUrl", "download_url", "url", "cdnUrl");
    }
}
