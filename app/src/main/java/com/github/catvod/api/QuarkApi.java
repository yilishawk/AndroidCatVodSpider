package com.github.catvod.api;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.bean.quark.Cache;
import com.github.catvod.bean.quark.Item;
import com.github.catvod.bean.quark.ShareData;
import com.github.catvod.bean.quark.User;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;
import com.github.catvod.spider.Init;
import com.github.catvod.spider.Proxy;
import com.github.catvod.utils.*;
import com.google.gson.Gson;
import org.apache.commons.lang3.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class QuarkApi {
    private String apiUrl = "https://drive-pc.quark.cn/1/clouddrive/";
    private String cookie = "";
    private String ckey = "";
    private Map<String, Map<String, Object>> shareTokenCache = new HashMap<>();
    private String pr = "pr=ucpro&fr=pc";
    private List<String> subtitleExts = Arrays.asList(".srt", ".ass", ".scc", ".stl", ".ttml");
    private Map<String, String> saveFileIdCaches = new HashMap<>();
    private String saveDirId = null;
    private String saveDirName = "TV";
    private boolean isVip = false;
    private final Cache cache;
    private ScheduledExecutorService service;


    private AlertDialog dialog;
    private String serviceTicket;

    public Object[] proxyVideo(Map<String, String> params) throws Exception {
        String url = Util.base64Decode(params.get("url"));
        Map header = new Gson().fromJson(Util.base64Decode(params.get("header")), Map.class);
        if (header == null) header = new HashMap<>();
        // 编码 header 里的 Cookie/UA/Referer 与直链成对，不能被播放器请求头覆盖，只补 Range
        for (String key : params.keySet()) {
            if ("Range".equalsIgnoreCase(key) && params.get(key) != null) {
                header.put("Range", params.get(key));
            }
        }
        boolean m3u8 = Util.getExt(url).contains("m3u8");
        SpiderDebug.log("quark proxyVideo m3u8=" + m3u8 + " range=" + header.get("Range"));
        if (m3u8) {
            return getM3u8(url, header);
        }
        return ProxyVideo.proxyMultiThread(url, header);
    }

    /**
     * 代理m3u8
     *
     * @param url
     * @param header
     * @return
     */
    private Object[] getM3u8(String url, Map header) {

        OkResult result = OkHttp.get(url, new HashMap<>(), header);
        String body = result.getBody() == null ? "" : result.getBody();
        String[] m3u8Arr = body.split("\n");
        List<String> listM3u8 = new ArrayList<>();

        String site = url.substring(0, url.lastIndexOf("/") + 1);
        int mediaId = 0;
        for (String oneLine : m3u8Arr) {
            String thisOne = oneLine.trim();
            if (!thisOne.isEmpty() && !thisOne.startsWith("#") && thisOne.contains(".ts")) {
                // 绝对分片原样代理，相对分片才拼 playlist 目录，避免拼出 site+https://... 的坏地址
                String segment = thisOne.startsWith("http://") || thisOne.startsWith("https://") ? thisOne : site + thisOne;
                thisOne = proxyVideoUrl(segment, header);
                mediaId++;
            }
            listM3u8.add(thisOne);
        }
        SpiderDebug.log("quark getM3u8 code=" + result.getCode() + " segments=" + mediaId);
        String m3u8Str = TextUtils.join("\n", listM3u8);
        Map<String, List<String>> resp = result.getResp();
        List<String> contentTypes = resp == null ? null : resp.get("Content-Type");
        String contentType = contentTypes == null || contentTypes.isEmpty() || contentTypes.get(0) == null
                ? "application/vnd.apple.mpegurl" : contentTypes.get(0);

        Map<String, String> respHeaders = new HashMap<>();
        if (resp != null) {
            for (String key : resp.keySet()) {
                List<String> values = resp.get(key);
                if (values != null && !values.isEmpty() && values.get(0) != null) respHeaders.put(key, values.get(0));
            }
        }
        return new Object[]{result.getCode(), contentType, new ByteArrayInputStream(m3u8Str.getBytes(Charset.forName("UTF-8"))), respHeaders};
    }

    private static class Loader {
        static volatile QuarkApi INSTANCE = new QuarkApi();
    }

    public static QuarkApi get() {
        return QuarkApi.Loader.INSTANCE;
    }

    public void setCookie(String token) throws Exception {
        if (StringUtils.isNoneBlank(token)) {
            this.cookie = token;
            initUserInfo();
        }
    }

    private Map<String, String> getHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch");
        headers.put("Referer", "https://pan.quark.cn/");
        headers.put("Content-Type", "application/json");
        headers.put("Cookie", cookie);
        headers.put("Host", "drive-pc.quark.cn");
        return headers;
    }

    private Map<String, String> getWebHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch");
        headers.put("Referer", "https://pan.quark.cn/");
        headers.put("Cookie", cookie);
        return headers;
    }

    public void initQuark(String cookie) throws Exception {
        this.ckey = Util.MD5(cookie);
        this.cookie = cookie;
        this.isVip = getVip();
    }

    private QuarkApi() {
        Init.checkPermission();

        cache = Cache.objectFrom(Path.read(getCache()));
    }

    public File getCache() {
        return Path.tv("quark");
    }

    public Vod getVod(ShareData shareData) throws Exception {
        getShareToken(shareData);
        List<Item> files = new ArrayList<>();
        List<Item> subs = new ArrayList<>();
        try {
            List<Map<String, Object>> listData = listFile(1, shareData, files, subs, shareData.getShareId(), shareData.getFolderId(), 1);

        } catch (Exception e) {
            SpiderDebug.log("资源已取消:" + e.getMessage());
            Notify.show("资源已经取消");
            throw new RuntimeException(e);
        }

        List<String> playFrom = QuarkApi.get().getPlayFormatList();

        List<String> playFromtmp = new ArrayList<>();
        playFromtmp.add("quark原画");
        playFromtmp.add("quark原画直链");
        for (String s : playFrom) {
            playFromtmp.add("quark" + s);
        }

        List<String> playUrl = new ArrayList<>();

        if (files.isEmpty()) {
            return null;
        }
        for (int i = 0; i < files.get(files.size() - 1).getShareIndex(); i++) {
            for (int index = 0; index < playFromtmp.size(); index++) {
                List<String> vodItems = new ArrayList<>();
                for (Item video_item : files) {
                    if (video_item.getShareIndex() == i + 1) {
                        vodItems.add(video_item.getEpisodeUrl("电影"));// + findSubs(video_item.getName(), subs));
                    }
                }
                playUrl.add(TextUtils.join("#", vodItems));
            }
        }


        SpiderDebug.log("quark detail playFrom=" + playFromtmp + " groups=" + playUrl.size() + " files=" + files.size() + " vip=" + isVip);
        Vod vod = new Vod();
        vod.setVodId("");
        vod.setVodContent("");
        vod.setVodPic("");
        vod.setVodName("");
        vod.setVodPlayUrl(TextUtils.join("$$$", playUrl));
        vod.setVodPlayFrom(TextUtils.join("$$$", playFromtmp));
        vod.setTypeName("夸克云盘");
        return vod;
    }

    public String playerContent(String[] split, String flag) throws Exception {
        String fileId = split[0], fileToken = split[1], shareId = split[2], stoken = split[3];
        SpiderDebug.log("quark player flag=" + flag);
        String playUrl;
        if (flag.contains("quark原画")) {
            playUrl = this.getDownload(shareId, stoken, fileId, fileToken, true);
            if (StringUtils.isAllBlank(playUrl)) {
                SpiderDebug.log("quark player original empty");
                Notify.show("夸克原画取链失败");
                return Result.error("夸克原画取链失败");
            }
            // 原画默认走壳子多线程代理（proxyMultiThread）绕单连接限速；
            // 「原画直链」线路保留直出回退，也可 A/B 对比速度。
            // header 在取链后拼，带最新 __puus 与直链成对
            Map<String, String> header = getHeaders();
            header.remove("Host");
            header.remove("Content-Type");
            if (flag.contains("直链")) {
                SpiderDebug.log("quark player original direct host=" + hostOf(playUrl));
                return Result.get().url(playUrl).header(header).string();
            }
            SpiderDebug.log("quark player original proxy host=" + hostOf(playUrl));
            return Result.get().url(proxyVideoUrl(playUrl, header)).header(header).string();
        } else {
            playUrl = this.getLiveTranscoding(shareId, stoken, fileId, fileToken, flag);
            if (StringUtils.isAllBlank(playUrl)) {
                SpiderDebug.log("quark player transcoding empty flag=" + flag);
                Notify.show("夸克转码取链失败");
                return Result.error("夸克转码取链失败");
            }
            Map<String, String> header = getHeaders();
            header.remove("Host");
            header.remove("Content-Type");
            SpiderDebug.log("quark player transcoding host=" + hostOf(playUrl));
            return Result.get().url(proxyVideoUrl(playUrl, header)).header(header).string();
        }
    }

    private String hostOf(String url) {
        try { return new java.net.URL(url).getHost(); } catch (Exception e) { return ""; }
    }

    private boolean probe(String url) {
        try {
            Map<String, String> header = getHeaders();
            header.remove("Host");
            header.remove("Content-Type");
            header.put("Range", "bytes=0-0");
            OkResult r = OkHttp.get(url, new HashMap<>(), header);
            SpiderDebug.log("quark probe code=" + r.getCode() + " host=" + hostOf(url));
            return r.getCode() == 200 || r.getCode() == 206;
        } catch (Exception e) {
            SpiderDebug.log("quark probe error=" + e.getMessage());
            return false;
        }
    }

    private String proxyVideoUrl(String url, Map<String, String> header) {
        return String.format(Proxy.getUrl() + "?do=quark&type=video&url=%s&header=%s", Util.base64Encode(url.getBytes(Charset.defaultCharset())), Util.base64Encode(Json.toJson(header).getBytes(Charset.defaultCharset())));
    }

    /**
     * @param url
     * @param params get 参数
     * @param data   post json
     * @param retry
     * @param method
     * @return
     * @throws Exception
     */
    private String api(String url, Map<String, String> params, Map<String, Object> data, Integer retry, String method) throws Exception {


        int leftRetry = retry != null ? retry : 3;
        if (StringUtils.isAllBlank(cookie)) {
            this.initUserInfo();
            return api(url, params, data, leftRetry - 1, method);
        }
        OkResult okResult;
        if ("GET".equals(method)) {
            okResult = OkHttp.get(this.apiUrl + url, params, getHeaders());
        } else {
            okResult = OkHttp.post(this.apiUrl + url, Json.toJson(data), getHeaders());
        }
        if (okResult.getResp().get("Set-Cookie") != null) {
            Matcher matcher = Pattern.compile("__puus=([^;]+)").matcher(StringUtils.join(okResult.getResp().get("Set-Cookie"), ";;;"));
            if (matcher.find()) {
                Matcher cookieMatcher = Pattern.compile("__puus=([^;]+)").matcher(this.cookie);
                if (cookieMatcher.find() && !cookieMatcher.group(1).equals(matcher.group(1))) {
                    this.cookie = this.cookie.replaceAll("__puus=[^;]+", "__puus=" + matcher.group(1));
                } else {
                    this.cookie = this.cookie + ";__puus=" + matcher.group(1);
                }
            }
        }

        if (okResult.getCode() != 200 && leftRetry > 0) {
            SpiderDebug.log("api error code:" + okResult.getCode());
            Thread.sleep(1000);
            return api(url, params, data, leftRetry - 1, method);
        }
        return okResult.getBody();
    }

    public void initUserInfo() {
        try {
            SpiderDebug.log("initUserInfo...");

            //extend没有cookie，从缓存中获取
            if (StringUtils.isAllBlank(cookie)) {
                SpiderDebug.log(" cookie from ext is empty...");
                cookie = cache.getUser().getCookie();
            }
            //获取到cookie，初始化quark，并且把cookie缓存一次
            if (StringUtils.isNoneBlank(cookie) && cookie.contains("__pus")) {
                SpiderDebug.log(" initQuark ...");
                initQuark(this.cookie);
                cache.setUser(User.objectFrom(this.cookie));
                return;
            }

            //没有cookie，也没有serviceTicket，抛出异常，提示用户重新登录
            if (StringUtils.isAllBlank(cookie) && StringUtils.isAllBlank(serviceTicket)) {
                SpiderDebug.log("cookie为空");
                throw new RuntimeException("cookie为空");
            }

            String token = serviceTicket;
            OkResult result = OkHttp.get("https://pan.quark.cn/account/info?st=" + token + "&lw=scan", new HashMap<>(), getWebHeaders());
            Map json = Json.parseSafe(result.getBody(), Map.class);
            SpiderDebug.log("quark account/info success=" + (json == null ? null : json.get("success")) + " code=" + result.getCode());
            if (json != null && Boolean.TRUE.equals(json.get("success"))) {
                List<String> cookies = result.getResp().get("set-Cookie");
                List<String> cookieList = new ArrayList<>();
                if (cookies != null) for (String cookie : cookies) {
                    cookieList.add(cookie.split(";")[0]);
                }
                String joined = TextUtils.join(";", cookieList);
                this.cookie = (this.cookie == null || this.cookie.isEmpty() || this.cookie.endsWith(";")) ? this.cookie + joined : this.cookie + ";" + joined;

                cache.setUser(User.objectFrom(this.cookie));
                if (cache.getUser().getCookie().isEmpty()) throw new Exception("quark cookie cache empty");
                initQuark(this.cookie);
                Notify.show("夸克登录成功");
            } else {
                Notify.show("夸克登录失败：账号信息校验未通过，请重新扫码");
                cache.getUser().clean();
                stopService();
                return;
            }

        } catch (Exception e) {
            cache.getUser().clean();
            e.printStackTrace();
            stopService();
            startFlow();
        } finally {
            // 只等扫码完成信号：轮询服务在跑才等（最长 125s），否则立即返回不死等
            boolean polling = service != null && !service.isShutdown();
            long deadline = SystemClock.elapsedRealtime() + (polling ? 125_000 : 0);
            while (cache.getUser().getCookie().isEmpty() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(250);
            if (polling && cache.getUser().getCookie().isEmpty()) Notify.show("夸克登录失败：未完成扫码或登录超时");
        }
    }

    /**
     * 获取二维码登录的令牌
     *
     * @return 返回包含二维码登录令牌的字符串
     */
    private String getTokenForQrcodeLogin() {
        Map<String, String> params = new HashMap<>();
        params.put("client_id", "532");
        params.put("v", "1.2");
        params.put("request_id", UUID.randomUUID().toString());
        // 扫码前清旧 cookie，避免残留污染新登录
        this.cookie = "";
        cache.getUser().clean();
        OkResult res = OkHttp.get("https://uop.quark.cn/cas/ajax/getTokenForQrcodeLogin", params, new HashMap<>());
        if (this.cookie.isEmpty()) {
            List<String> cookies = res.getResp().get("set-Cookie");
            List<String> cookieList = new ArrayList<>();
            if (cookies != null) for (String cookie : cookies) {
                cookieList.add(cookie.split(";")[0]);
            }
            this.cookie = TextUtils.join(";", cookieList);
        }
        Map<String, Object> json = Json.parseSafe(res.getBody(), Map.class);
        SpiderDebug.log("quark getToken message=" + (json == null ? null : json.get("message")));
        if (json != null && Objects.equals(json.get("message"), "ok")) {
            String token = (String) ((Map<String, Object>) ((Map<String, Object>) json.get("data")).get("members")).get("token");
            SpiderDebug.log("quark qr token empty=" + (token == null || token.isEmpty()));
            return token == null ? "" : token;
        }
        Notify.show("夸克登录失败：获取二维码令牌失败");
        return "";
    }


    /**
     * 获取二维码内容
     * <p>
     * 此方法用于生成二维码的URL内容该URL用于二维码登录，包含了登录所需的token和客户端信息
     *
     * @return 返回包含token的二维码URL字符串
     */
    private String getQrCodeToken() {
        // 获取用于二维码登录的token
        String token = getTokenForQrcodeLogin();
        // 组装二维码URL，包含token和客户端标识
        return token;
    }


    public ShareData getShareData(String url) {
        Pattern pattern = Pattern.compile("https://pan\\.quark\\.cn/s/([^\\\\|#/]+)");
        Matcher matcher = pattern.matcher(url);
        if (matcher.find()) {
            return new ShareData(matcher.group(1), "0");
        }
        return null;
    }

    private boolean getVip() throws Exception {
        Map<String, Object> listData = Json.parseSafe(api("member?pr=ucpro&fr=pc&uc_param_str=&fetch_subscribe=true&_ch=home&fetch_identity=true", null, null, 0, "GET"), Map.class);
        Object data = listData == null ? null : listData.get("data");
        Object memberType = data instanceof Map ? ((Map<?, ?>) data).get("member_type") : null;
        SpiderDebug.log("quark member_type=" + memberType);
        return memberType != null && memberType.toString().contains("VIP");
    }

    public List<String> getPlayFormatList() {
        // 转码档：普画(low) 保底，高清(high/normal) 试档——接口是否给非 VIP 由真机定，
        // 高清取不到只影响该线路，不动普画；VIP 另加 4K
        if (this.isVip) return Arrays.asList("4K", "高清", "普画");
        return Arrays.asList("高清", "普画");
    }

    private List<String> getPlayFormatQuarkList() {
        if (this.isVip) return Arrays.asList("4k", "high", "low");
        return Arrays.asList("high", "low");
    }

    private void getShareToken(ShareData shareData) throws Exception {
        if (!this.shareTokenCache.containsKey(shareData.getShareId())) {
            this.shareTokenCache.remove(shareData.getShareId());
            Map<String, Object> shareToken = Json.parseSafe(api("share/sharepage/token?" + this.pr, Collections.emptyMap(), Map.of("pwd_id", shareData.getShareId(), "passcode", shareData.getSharePwd() == null ? "" : shareData.getSharePwd()), 0, "POST"), Map.class);
            if (shareToken.containsKey("data") && ((Map<String, Object>) shareToken.get("data")).containsKey("stoken")) {
                this.shareTokenCache.put(shareData.getShareId(), (Map<String, Object>) shareToken.get("data"));
            }
        }
    }

    private List<Map<String, Object>> listFile(int shareIndex, ShareData shareData, List<Item> videos, List<Item> subtitles, String shareId, String folderId, Integer page) throws Exception {
        int prePage = 200;
        page = page != null ? page : 1;

        Map<String, Object> listData = Json.parseSafe(api("share/sharepage/detail?" + this.pr + "&pwd_id=" + shareId + "&stoken=" + encodeURIComponent((String) this.shareTokenCache.get(shareId).get("stoken")) + "&pdir_fid=" + folderId + "&force=0&_page=" + page + "&_size=" + prePage + "&_sort=file_type:asc,file_name:asc", Collections.emptyMap(), Collections.emptyMap(), 0, "GET"), Map.class);
        if (listData.get("data") == null) return Collections.emptyList();
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) listData.get("data")).get("list");
        if (items == null) return Collections.emptyList();
        List<Map<String, Object>> subDir = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (Boolean.TRUE.equals(item.get("dir"))) {
                subDir.add(item);
            } else if (Boolean.TRUE.equals(item.get("file")) && (Util.isMedia((String) item.get("file_name")))) {
                if ((Double) item.get("size") < 1024 * 1024 * 5) continue;
                item.put("stoken", this.shareTokenCache.get(shareData.getShareId()).get("stoken"));
                videos.add(Item.objectFrom(item, shareData.getShareId(), shareIndex));
            } else if ("file".equals(item.get("type")) && this.subtitleExts.contains("." + Util.getExt((String) item.get("file_name")))) {
                subtitles.add(Item.objectFrom(item, shareData.getShareId(), shareIndex));
            }
        }
        if (page < Math.ceil((double) ((Map<String, Object>) listData.get("metadata")).get("_total") / prePage)) {
            List<Map<String, Object>> nextItems = listFile(shareIndex, shareData, videos, subtitles, shareId, folderId, page + 1);
            items.addAll(nextItems);
        }
        for (Map<String, Object> dir : subDir) {
            List<Map<String, Object>> subItems = listFile(shareIndex, shareData, videos, subtitles, shareId, dir.get("fid").toString(), null);
            items.addAll(subItems);
        }
        return items;
    }

    private Map<String, Object> findBestLCS(Item mainItem, List<Item> targetItems) {
        List<Map<String, Object>> results = new ArrayList<>();
        int bestMatchIndex = 0;
        for (int i = 0; i < targetItems.size(); i++) {
            Util.LCSResult currentLCS = Util.lcs(mainItem.getName(), targetItems.get(i).getName());
            Map<String, Object> result = new HashMap<>();
            result.put("target", targetItems.get(i));
            result.put("lcs", currentLCS);
            results.add(result);
            if (currentLCS.length > results.get(bestMatchIndex).get("lcs").toString().length()) {
                bestMatchIndex = i;
            }
        }
        Map<String, Object> bestMatch = results.get(bestMatchIndex);
        Map<String, Object> finalResult = new HashMap<>();
        finalResult.put("allLCS", results);
        finalResult.put("bestMatch", bestMatch);
        finalResult.put("bestMatchIndex", bestMatchIndex);
        return finalResult;
    }

    public void getFilesByShareUrl(int shareIndex, String shareInfo, List<Item> videos, List<Item> subtitles) throws Exception {
        ShareData shareData = getShareData((String) shareInfo);
        if (shareData == null) return;
        getShareToken(shareData);
        if (!this.shareTokenCache.containsKey(shareData.getShareId())) return;
        listFile(shareIndex, shareData, videos, subtitles, shareData.getShareId(), shareData.getFolderId(), 1);
        if (!subtitles.isEmpty()) {
            for (Item video : videos) {
                Map<String, Object> matchSubtitle = findBestLCS(video, subtitles);
                if (matchSubtitle.get("bestMatch") != null) {
                    video.setSubtitle((String) ((Map<String, Object>) matchSubtitle.get("bestMatch")).get("target"));
                }
            }
        }
    }

    private void clean() {
        saveFileIdCaches.clear();
    }

    private void clearSaveDir() throws Exception {
        Map<String, Object> listData = Json.parseSafe(api("file/sort?" + this.pr + "&pdir_fid=" + this.saveDirId + "&_page=1&_size=200&_sort=file_type:asc,updated_at:desc", Collections.emptyMap(), Collections.emptyMap(), 0, "GET"), Map.class);

        if (listData.get("data") != null) {
            List<Map<String, Object>> fileList = (List<Map<String, Object>>) ((Map<String, Object>) listData.get("data")).get("list");
            if (fileList.size() >= 10) {
                List<String> fileIdsToDelete = new ArrayList<>();
                for (Map<String, Object> file : fileList) {
                    fileIdsToDelete.add((String) file.get("fid"));
                }
                api("file/delete?" + this.pr + "&uc_param_str=", Collections.emptyMap(), Map.of("action_type", 2, "filelist", fileIdsToDelete, "exclude_fids", Collections.emptyList()), 0, "POST");
            }
        }
    }

    private void createSaveDir(boolean clean) throws Exception {
        if (this.saveDirId != null) {
            if (clean) clearSaveDir();
            return;
        }

        Map<String, Object> listData = Json.parseSafe(api("file/sort?" + this.pr + "&pdir_fid=0&_page=1&_size=200&_sort=file_type:asc,updated_at:desc", Collections.emptyMap(), Collections.emptyMap(), 0, "GET"), Map.class);
        if (listData.get("data") != null) {
            for (Map<String, Object> item : (List<Map<String, Object>>) ((Map<String, Object>) listData.get("data")).get("list")) {
                if (this.saveDirName.equals(item.get("file_name"))) {
                    this.saveDirId = item.get("fid").toString();
                    clearSaveDir();
                    break;
                }
            }
        }
        if (this.saveDirId == null) {
            Map<String, Object> create = Json.parseSafe(api("file?" + this.pr, Collections.emptyMap(), Map.of("pdir_fid", "0", "file_name", this.saveDirName, "dir_path", "", "dir_init_lock", "false"), 0, "POST"), Map.class);
            if (create.get("data") != null && ((Map<String, Object>) create.get("data")).get("fid") != null) {
                this.saveDirId = ((Map<String, Object>) create.get("data")).get("fid").toString();
            }
        }
    }

    private String save(String shareId, String stoken, String fileId, String fileToken, boolean clean) throws Exception {
        createSaveDir(clean);
        if (clean) {
            clean();
        }
        if (this.saveDirId == null) return null;
        if (stoken == null) {
            getShareToken(new ShareData(shareId, null));
            if (!this.shareTokenCache.containsKey(shareId)) return null;
        }

        Map<String, Object> saveResult = Json.parseSafe(api("share/sharepage/save?" + this.pr, null, Map.of("fid_list", List.of(fileId), "fid_token_list", List.of(fileToken), "to_pdir_fid", this.saveDirId, "pwd_id", shareId, "stoken", stoken != null ? stoken : (String) this.shareTokenCache.get(shareId).get("stoken"), "pdir_fid", "0", "scene", "link"), 0, "POST"), Map.class);
        if (saveResult.get("data") != null && ((Map<Object, Object>) saveResult.get("data")).get("task_id") != null) {
            int retry = 0;
            while (true) {

                Map<String, Object> taskResult = Json.parseSafe(api("task?" + this.pr + "&task_id=" + ((Map<String, Object>) saveResult.get("data")).get("task_id") + "&retry_index=" + retry, Collections.emptyMap(), Collections.emptyMap(), 0, "GET"), Map.class);
                if (taskResult.get("data") != null && ((Map<Object, Object>) taskResult.get("data")).get("save_as") != null && ((Map<Object, Object>) ((Map<Object, Object>) taskResult.get("data")).get("save_as")).get("save_as_top_fids") != null && ((List<String>) ((Map<String, Object>) ((Map<String, Object>) taskResult.get("data")).get("save_as")).get("save_as_top_fids")).size() > 0) {
                    return ((List<String>) ((Map<String, Object>) ((Map<Object, Object>) taskResult.get("data")).get("save_as")).get("save_as_top_fids")).get(0);
                }
                retry++;
                if (retry > 15) break;
                Thread.sleep(1000);
            }
        }
        SpiderDebug.log("quark save failed shareId=" + shareId);
        return null;
    }

    private String getLiveTranscoding(String shareId, String stoken, String fileId, String fileToken, String flag) throws Exception {
        if (!this.saveFileIdCaches.containsKey(fileId)) {
            String saveFileId = save(shareId, stoken, fileId, fileToken, true);
            if (saveFileId == null) return null;
            this.saveFileIdCaches.put(fileId, saveFileId);
        }

        Map<String, Object> transcoding = Json.parseSafe(api("file/v2/play?" + this.pr, Collections.emptyMap(), Map.of("fid", this.saveFileIdCaches.get(fileId), "resolutions", "normal,low,high,super,2k,4k", "supports", "fmp4"), 0, "POST"), Map.class);
        if (transcoding != null && transcoding.get("data") != null && ((Map<Object, Object>) transcoding.get("data")).get("video_list") != null) {
            List<Map<String, Object>> videos = (List<Map<String, Object>>) ((Map<Object, Object>) transcoding.get("data")).get("video_list");
            List<Object> available = new ArrayList<>();
            for (Map<String, Object> video : videos) available.add(video.get("resolution"));
            SpiderDebug.log("quark transcoding flag=" + flag + " available=" + available);
            if (videos.isEmpty()) return null;
            // 高清优先 high 其次 normal；普画 low 其次 normal；4K 只认 4k
            List<String> wanted = flag.contains("4K") || flag.contains("4k") ? Arrays.asList("4k")
                    : flag.contains("高清") ? Arrays.asList("high", "normal", "super")
                    : Arrays.asList("low", "normal");
            for (String format : wanted) {
                for (Map<String, Object> video : videos) {
                    if (format.equals(video.get("resolution")) && video.get("video_info") != null) {
                        String url = (String) ((Map<String, Object>) video.get("video_info")).get("url");
                        if (StringUtils.isNoneBlank(url)) return url;
                    }
                }
            }
            if (flag.contains("高清")) return null;
            Map<String, Object> first = videos.get(0);
            return first.get("video_info") == null ? null : (String) ((Map<String, Object>) first.get("video_info")).get("url");
        }
        SpiderDebug.log("quark transcoding empty flag=" + flag);
        return null;
    }

    private String getDownload(String shareId, String stoken, String fileId, String fileToken, boolean clean) throws Exception {
        // 免转存优先：分享凭证直接交 file/download 换直链，失败再回退转存
        try {
            Map<String, Object> direct = Json.parseSafe(api("file/download?" + this.pr + "&uc_param_str=", Collections.emptyMap(), Map.of("fids", List.of(fileId), "fids_token", List.of(fileToken), "pwd_id", shareId, "stoken", stoken, "speedup_session", "", "token", ""), 0, "POST"), Map.class);
            if (direct != null && direct.get("data") != null) {
                List<Map<String, Object>> data = (List<Map<String, Object>>) direct.get("data");
                if (!data.isEmpty() && data.get(0).get("download_url") != null) {
                    String url = data.get(0).get("download_url").toString();
                    if (probe(url)) { SpiderDebug.log("quark download no-save ok"); return url; }
                    SpiderDebug.log("quark download no-save probe failed, fallback save");
                }
            }
        } catch (Exception e) {
            SpiderDebug.log("quark download no-save error=" + e.getMessage() + ", fallback save");
        }
        if (!this.saveFileIdCaches.containsKey(fileId)) {
            String saveFileId = save(shareId, stoken, fileId, fileToken, clean);
            if (saveFileId == null) return null;
            this.saveFileIdCaches.put(fileId, saveFileId);
        }
        Map<String, Object> down = Json.parseSafe(api("file/download?" + this.pr + "&uc_param_str=", Collections.emptyMap(), Map.of("fids", List.of(this.saveFileIdCaches.get(fileId))), 0, "POST"), Map.class);
        if (down != null && down.get("data") != null) {
            List<Map<String, Object>> data = (List<Map<String, Object>>) down.get("data");
            if (!data.isEmpty() && data.get(0).get("download_url") != null) {
                String url = data.get(0).get("download_url").toString();
                SpiderDebug.log("quark download saved probe=" + probe(url));
                return url;
            }
        }
        SpiderDebug.log("quark download saved empty");
        return null;
    }

    // Helper method to convert bytes to hex string
    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // Encoding helper method
    private String encodeURIComponent(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private void startFlow() {
        Init.run(this::showInput);
    }

    private void showInput() {
        try {
            int margin = ResUtil.dp2px(16);
            LinearLayout frame = new LinearLayout(Init.context());
            frame.setOrientation(LinearLayout.VERTICAL);
            frame.setPadding(margin, margin, margin, margin);
            EditText input = new EditText(Init.context());
            frame.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout row = new LinearLayout(Init.context());
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button openApp = new Button(Init.context());
            openApp.setText("打开App授权");
            openApp.setOnClickListener(v -> onNeutral(true));
            Button qrCode = new Button(Init.context());
            qrCode.setText("二维码");
            qrCode.setOnClickListener(v -> onNeutral(false));
            LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            row.addView(openApp, buttonParams);
            row.addView(qrCode, buttonParams);
            frame.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            dialog = new AlertDialog.Builder(Init.getActivity()).setTitle("请输入cookie").setView(frame).setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, (dialog, which) -> onPositive(input.getText().toString())).show();
        } catch (Exception ignored) {
        }
    }

    private void onNeutral(boolean openApp) {
        dismiss();
        Init.execute(() -> getQRCode(openApp));
    }

    private void onPositive(String text) {
        dismiss();
        Init.execute(() -> {
            if (text.startsWith("http")) setToken(OkHttp.string(text));
            else setToken(text);
        });
    }

    private void getQRCode(boolean openApp) {
        String token = getQrCodeToken();
        String url = "https://su.quark.cn/4_eMHBJ?uc_param_str=&token=" + token + "&client_id=532&ssb=weblogin&uc_biz_str=S%3Acustom%7COPT%3ASAREA%400%7COPT%3AIMMERSIVE%401%7COPT%3ABACK_BTN_STYLE%400";
        Init.run(() -> openApp(url, token, openApp));
    }

    private void openApp(String url, String token, boolean openApp) {
        try {
            boolean opened = false;
            if (openApp) {
                for (String pkg : new String[]{"com.quark.browser", "com.quark.clouddrive"}) {
                    try {
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        intent.setPackage(pkg);
                        Init.getActivity().startActivity(intent);
                        opened = true;
                        break;
                    } catch (Exception ignored) {
                    }
                }
            }
            if (opened) Notify.show("已拉起夸克App，请确认登录");
            else showQRCode(url);
        } finally {
            Map<String, String> map = new HashMap<>();
            map.put("token", token);
            Init.execute(() -> startService(map));
        }
    }

    private void showQRCode(String content) {
        try {
            int size = ResUtil.dp2px(240);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
            ImageView image = new ImageView(Init.context());
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setImageBitmap(QRCode.getBitmap(content, size, 2));
            FrameLayout frame = new FrameLayout(Init.context());
            params.gravity = Gravity.CENTER;
            frame.addView(image, params);
            dialog = new AlertDialog.Builder(Init.getActivity()).setView(frame).setOnCancelListener(this::dismiss).setOnDismissListener(this::dismiss).show();
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            Notify.show("请使用夸克网盘App扫描二维码");
        } catch (Exception ignored) {
        }
    }

    private void startService(Map<String, String> params) {
        SpiderDebug.log("----startservice");
        params.put("client_id", "532");
        params.put("v", "1.2");
        params.put("request_id", UUID.randomUUID().toString());
        service = Executors.newScheduledThreadPool(1);
      /*  timer = new Timer(true);
         TimerTask task = new TimerTask()
        {
            @Override
            public void run() {
                SpiderDebug.log("----scheduleAtFixedRate"+new Date().toString());
                String result = OkHttp.string("https://uop.quark.cn/cas/ajax/getServiceTicketByQrcodeToken", params, getWebHeaders());
               Map<String,Object> json = Json.parseSafe(result, Map.class);
                if (json.get("status").equals(2000000)) {
                    setToken((String) ((Map<String,Object>)((Map<String,Object>)json.get("data")).get("members")).get("service_ticket"));

                }
            }
        };
        timer.schedule(task, 1000, 2000);*/

        final long deadline = SystemClock.elapsedRealtime() + 120_000;
        service.scheduleWithFixedDelay(() -> {
            try {
                if (SystemClock.elapsedRealtime() > deadline) {
                    Notify.show("夸克登录失败：二维码已过期，请重新扫码");
                    stopService();
                    return;
                }
                SpiderDebug.log("----scheduleAtFixedRate" + new Date().toString());
                String result = OkHttp.string("https://uop.quark.cn/cas/ajax/getServiceTicketByQrcodeToken", params, getWebHeaders());
                Map<String, Object> json = Json.parseSafe(result, Map.class);
                Object status = json == null ? null : json.get("status");
                SpiderDebug.log("quark qr poll status=" + status);
                if (status instanceof Number && ((Number) status).doubleValue() == 2000000) {
                    setToken((String) ((Map<String, Object>) ((Map<String, Object>) json.get("data")).get("members")).get("service_ticket"));
                }
            } catch (Exception e) {
                SpiderDebug.log("夸克扫码轮询异常: " + e.getMessage());
            }
        }, 1, 3, TimeUnit.SECONDS);
    }

    private void setToken(String value) {
        this.serviceTicket = value;
        SpiderDebug.log("ServiceTicket:" + value);
        // 不再把 serviceTicket 明文弹到屏幕
        initUserInfo();
        stopService();
    }

    private void stopService() {
        if (service != null) service.shutdownNow();


        Init.run(this::dismiss);
    }

    private void dismiss(DialogInterface dialog) {
        stopService();
    }

    private void dismiss() {
        try {
            if (dialog != null) dialog.dismiss();
        } catch (Exception ignored) {
        }
    }

}

