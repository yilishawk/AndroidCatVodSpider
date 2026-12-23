package com.github.catvod.api;

import android.app.AlertDialog;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;

import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;
import com.github.catvod.spider.Init;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Notify;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.ResUtil;
import com.github.catvod.utils.Util;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 115 网盘分享解析（免转存直链）。
 * 接口思路：webapi.115.com/share/snap 列分享目录，share/downurl 带分享者 user_id 直接取直链，
 * 不转存到自己的网盘。登录用 cookie（ext 或 /sdcard/TV/.pan115 缓存）。
 */
public class Pan115Api {

    private static final String API = "https://webapi.115.com";
    private static final String WEB_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final String CLIENT_UA = "Mozilla/5.0 115Browser/36.0.1";
    public static final String regex = "(https?://115(?:cdn|rc)?\\.com/(?:s/)?sw[A-Za-z0-9]+[^\"\\s]*)";

    private volatile String cookie = "";

    private Pan115Api() {
        cookie = Path.read(getCache()).trim();
    }

    private static class Loader {
        static volatile Pan115Api INSTANCE = new Pan115Api();
    }

    public static Pan115Api get() {
        return Loader.INSTANCE;
    }

    public File getCache() {
        return Path.tv("pan115");
    }

    public void setCookie(String ext) {
        if (!TextUtils.isEmpty(ext)) {
            cookie = ext.trim();
            Path.write(getCache(), cookie);
        }
    }

    public boolean isLoggedIn() {
        return !TextUtils.isEmpty(cookie);
    }

    /** Introduce 登录入口：输入 cookie，校验后提示成功/失败。 */
    public void startFlow() {
        Init.run(() -> {
            try {
                int margin = ResUtil.dp2px(16);
                FrameLayout frame = new FrameLayout(Init.context());
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                params.setMargins(margin, margin, margin, margin);
                EditText input = new EditText(Init.context());
                input.setHint("UID=...; CID=...; SEID=...; KID=...");
                frame.addView(input, params);
                new AlertDialog.Builder(Init.getActivity()).setTitle("请输入115 cookie").setView(frame)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (d, w) -> Init.execute(() -> login(input.getText().toString())))
                        .show();
            } catch (Exception e) {
                Notify.show("115登录失败：" + e.getMessage());
            }
        });
    }

    private void login(String text) {
        String value = text == null ? "" : text.trim();
        if (value.startsWith("http")) value = OkHttp.string(value).trim();
        if (TextUtils.isEmpty(value)) {
            Notify.show("115登录失败：cookie 为空");
            return;
        }
        String old = cookie;
        cookie = value;
        if (checkLogin()) {
            Path.write(getCache(), cookie);
            Notify.show("115登录成功");
        } else {
            cookie = old;
            Notify.show("115登录失败：cookie 无效或已过期");
        }
    }

    private boolean checkLogin() {
        try {
            JsonObject json = Json.safeObject(OkHttp.string(API + "/user/info?ct=json", headers(WEB_UA, "https://115.com/")));
            return json.has("state") && json.get("state").getAsBoolean();
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, String> headers(String ua, String referer) {
        Map<String, String> h = new HashMap<>();
        h.put("User-Agent", ua);
        h.put("Referer", referer);
        h.put("X-Requested-With", "XMLHttpRequest");
        if (!TextUtils.isEmpty(cookie)) h.put("Cookie", cookie);
        return h;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    /** 解析分享链接：返回 [shareCode, receiveCode] */
    public static String[] parseShare(String url) {
        Matcher m = Pattern.compile("115(?:cdn|rc)?\\.com/s/(sw[A-Za-z0-9]+)").matcher(url);
        String code = null, pwd = "";
        if (m.find()) code = m.group(1);
        if (code == null) {
            m = Pattern.compile("115(?:cdn|rc)?\\.com/(sw[A-Za-z0-9]{8,})-([A-Za-z0-9]{4,8})").matcher(url);
            if (m.find()) {
                code = m.group(1);
                pwd = m.group(2);
            }
        }
        if (code == null) return null;
        Matcher p = Pattern.compile("[?&]password=([A-Za-z0-9]+)").matcher(url);
        if (p.find()) pwd = p.group(1);
        return new String[]{code, pwd};
    }

    public Vod getVod(String shareUrl) throws Exception {
        String[] share = parseShare(shareUrl);
        if (share == null) throw new Exception("115分享链接无法识别");
        List<String> urls = new ArrayList<>();
        String[] userId = {""};
        String[] title = {""};
        collect(share[0], share[1], "0", 0, urls, userId, title);
        Vod vod = new Vod();
        vod.setVodId(shareUrl);
        vod.setVodName(TextUtils.isEmpty(title[0]) ? "115网盘" : title[0]);
        vod.setVodPic("");
        vod.setVodPlayFrom("115原画");
        // 把 userId 补进每条播放 id（collect 时首层已拿到）
        List<String> fixed = new ArrayList<>();
        for (String u : urls) fixed.add(u.replace("++UID++", "++" + userId[0] + "++"));
        vod.setVodPlayUrl(TextUtils.join("#", fixed));
        return vod;
    }

    private void collect(String code, String pwd, String cid, int depth, List<String> urls, String[] userId, String[] title) throws Exception {
        if (depth > 5) return;
        int offset = 0;
        while (true) {
            String url = API + "/share/snap?share_code=" + enc(code) + "&receive_code=" + enc(pwd)
                    + "&offset=" + offset + "&limit=100&asc=0&cid=" + enc(cid) + "&format=json";
            String referer = "https://115cdn.com/s/" + code + (TextUtils.isEmpty(pwd) ? "" : "?password=" + pwd);
            JsonObject json = Json.safeObject(OkHttp.string(url, headers(WEB_UA, referer)));
            if (!json.has("state") || !json.get("state").getAsBoolean()) {
                String msg = json.has("error") ? json.get("error").getAsString() : "分享已失效或需要提取码";
                throw new Exception("115解析失败：" + msg);
            }
            JsonObject data = json.has("data") && json.get("data").isJsonObject() ? json.getAsJsonObject("data") : new JsonObject();
            if (data.has("userinfo") && data.get("userinfo").isJsonObject()) {
                JsonObject ui = data.getAsJsonObject("userinfo");
                if (ui.has("user_id")) userId[0] = ui.get("user_id").getAsString();
            }
            if (data.has("shareinfo") && data.get("shareinfo").isJsonObject()) {
                JsonObject si = data.getAsJsonObject("shareinfo");
                if (si.has("share_title")) title[0] = si.get("share_title").getAsString();
            }
            JsonArray list = data.has("list") && data.get("list").isJsonArray() ? data.getAsJsonArray("list") : new JsonArray();
            for (JsonElement e : list) {
                if (!e.isJsonObject()) continue;
                JsonObject item = e.getAsJsonObject();
                String name = item.has("n") ? item.get("n").getAsString() : "";
                String fid = item.has("fid") ? item.get("fid").getAsString() : "";
                boolean dir = item.has("fc") && item.get("fc").getAsInt() == 0;
                if (dir) {
                    String sub = item.has("cid") ? item.get("cid").getAsString() : "";
                    if (!TextUtils.isEmpty(sub)) collect(code, pwd, sub, depth + 1, urls, userId, title);
                } else if (!TextUtils.isEmpty(fid) && Util.isVideoFormat(name)) {
                    urls.add(name.replace("#", " ").replace("$", " ") + "$" + code + "++" + pwd + "++UID++" + fid);
                }
            }
            int count = data.has("count") ? data.get("count").getAsInt() : list.size();
            offset += list.size();
            if (list.size() == 0 || offset >= count) break;
        }
    }

    /** 免转存取直链：share/downurl（user_id 必须是分享者 UID，客户端 UA）。 */
    public String playerContent(String[] split) throws Exception {
        String code = split[0], pwd = split.length > 1 ? split[1] : "", userId = split.length > 2 ? split[2] : "", fid = split.length > 3 ? split[3] : "";
        String url = API + "/share/downurl?dl=1&user_id=" + enc(userId) + "&share_code=" + enc(code) + "&file_id=" + enc(fid)
                + (TextUtils.isEmpty(pwd) ? "" : "&receive_code=" + enc(pwd));
        String referer = "https://115cdn.com/s/" + code + (TextUtils.isEmpty(pwd) ? "" : "?password=" + pwd);
        OkResult result = OkHttp.get(url, new HashMap<>(), headers(CLIENT_UA, referer));
        JsonObject json = Json.safeObject(result.getBody());
        SpiderDebug.log("115 downurl state=" + (json.has("state") ? json.get("state") : "?"));
        JsonObject data = json.has("data") && json.get("data").isJsonObject() ? json.getAsJsonObject("data") : null;
        String fileUrl = "";
        if (data != null) {
            if (data.has("file_url_302")) fileUrl = data.get("file_url_302").getAsString();
            if (TextUtils.isEmpty(fileUrl) && data.has("file_url")) fileUrl = data.get("file_url").getAsString();
            if (TextUtils.isEmpty(fileUrl) && data.has("url") && data.get("url").isJsonObject()) {
                JsonObject u = data.getAsJsonObject("url");
                if (u.has("url")) fileUrl = u.get("url").getAsString();
            }
        }
        if (TextUtils.isEmpty(fileUrl)) {
            Notify.show(isLoggedIn() ? "115取链失败：分享失效或文件受限" : "115取链失败：请先在 Cookie设置 登录115");
            return Result.error("115取链失败");
        }
        Map<String, String> header = new HashMap<>();
        header.put("User-Agent", CLIENT_UA);
        header.put("Referer", "https://115.com/");
        if (!TextUtils.isEmpty(cookie)) header.put("Cookie", cookie);
        return Result.get().url(fileUrl).header(header).string();
    }
}
