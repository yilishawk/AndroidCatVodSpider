package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小蜜蜂影院 xmfyy.com / xmfyy.cc —— CatVod 静态网页爬虫
 * <p>
 * 目标工程：yilishhawk/AndroidCatVodSpider（multiThread 分支）
 * <p>
 * 【数据源：纯静态网页，无加密 / 无 CF 挑战 / 无 guard，curl 直连全通】
 * <pre>
 *   频道(5)  1电视剧  2电影  3动漫  4综艺  5短剧
 *   分类      /filter?channel=N&amp;type=ID&amp;area=地区&amp;year=年份&amp;sort=hot|score|time&amp;page=P
 *   搜索      /search?keyword=关键词        （不分页，服务端逐字模糊匹配）
 *   详情      /detail/{id}.html            （JSON-LD + 选集在 5 个 source-panel）
 *   播放      /api/play-url?vodId=&amp;playFrom=&amp;index=  → {code:200,url,mode:native}
 * </pre>
 *
 * <p>【播放线路（凯哥 2026-12-03 确认全都要）】
 * <pre>
 *   线路 key(data-key)   中文           说明
 *   qiyi          爱奇艺线路    302 链最终落 iQIYI CDN valipl.cp31.ott.cibntv.net（非加密 ts）✅活
 *   youku         优酷官方线路  同 svip.kfhhw.com 代理池 → 优酷 ✅活
 *   covip         自建线路      同代理池 ✅活
 *   jsm3u8        急速线路      vv.jisuzyv.com，AES-128 加密 m3u8（key 同目录相对路径 enc.key）✅活
 *   bfzym3u8      普通线路二    fengbao12.com，当前 502（暂不可用，保留兜底，恢复即活）
 * </pre>
 *
 * <p>【播放解析策略】
 * <ul>
 *   <li>detailContent 只下发每集占位符 {@code vodId$集名@playFrom@index}（不解析 m3u8，
 *       因 /api/play-url 有抖动，一次全量解析必挂），多源用 {@code $$$} 分隔。</li>
 *   <li>playerContent 收到占位符后，按「本线路 + 其余线路」顺序实时调 /api/play-url 拉 m3u8，
 *       单源失败/无地址自动顺延下一个源；同一源重试 1 次抗抖动。拿到即 m3u8 直链
 *       （parse=0，壳子直接起播，不再二次解析）。</li>
 *   <li>带 Referer=xmfyy 首页给播放器：爱奇艺/优酷 CDN 分片校验来源。</li>
 * </ul>
 *
 * <p>站点 ext 可覆盖：{@code {"host":"https://www.xmfyy.cc"}}，默认 https://www.xmfyy.com。
 */
public class Xmfyy extends Spider {

    private static final String DEFAULT_HOST = "https://www.xmfyy.com";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/160.0.0.0 Safari/537.36";
    /** 播放分片请求的 Referer（CDN 校验来源） */
    private static final String REFERER = "https://www.xmfyy.com/";

    /** 每页条数（/filter 每页 12 条；data-totalpages 给总页数） */
    private static final int PAGE_SIZE = 12;

    /**
     * 分类。type_id 直接等于频道号（1-5）。
     * type_flag 用「channel=N」前缀，让 categoryContent 能反推频道。
     */
    private static final Class[] CATES = {
            new Class("1", "电视剧"),
            new Class("2", "电影"),
            new Class("3", "动漫"),
            new Class("4", "综艺"),
            new Class("5", "短剧"),
    };

    /** 地区筛选值（/filter 的 area 参数，中文，URL 编码后传） */
    private static final String[] AREAS = {
            "大陆", "港台", "韩国", "日本", "美国", "英国", "法国", "德国", "泰国", "印度", "台湾", "其他"
    };

    /** 排序维度（/filter 的 sort 参数，服务端固定值） */
    private static final String[] SORTS = {"hot", "score", "time"};

    /**
     * 各频道「类型(type)」筛选：value 传数字 ID（/filter?channel=N&type=ID）。
     * 用「显示名」做 key（catvod 列表项 v=显示名），value 映射到真实 type ID。
     * ID 从各频道 filter 页的 filter-btn 实测提取（2026-12-03）。
     */
    private static final String[][] TYPES = {
            // 频道 1：电视剧
            {"全部", ""},
            {"剧情", "7"}, {"古装", "9"}, {"战争", "10"}, {"谍战", "11"}, {"爱情", "12"}, {"罪案", "13"},
            {"悬疑", "14"}, {"家庭", "15"}, {"军旅", "16"}, {"喜剧", "17"}, {"都市", "18"}, {"武侠", "19"},
            {"言情", "20"}, {"偶像", "21"}, {"青春", "22"}, {"农村", "23"}, {"穿越", "24"}, {"奇幻", "25"},
            {"历史", "26"}, {"年代", "27"}, {"科幻", "28"}, {"生活", "29"}, {"励志", "31"}, {"婚姻", "32"},
            {"警匪", "33"}, {"犯罪", "34"}, {"推理", "35"}, {"商战", "36"}, {"宫廷", "37"}, {"仙侠", "38"},
            {"神话", "39"}, {"动作", "40"}, {"复仇", "41"}, {"惊悚", "42"},
            // 频道 2：电影
            {"动作", "43"}, {"喜剧", "44"}, {"爱情", "45"}, {"科幻", "46"}, {"恐怖", "47"}, {"剧情", "48"},
            {"战争", "49"}, {"犯罪", "50"}, {"惊悚", "51"}, {"冒险", "52"}, {"悬疑", "53"}, {"动画", "54"},
            {"武侠", "55"}, {"古装", "56"}, {"历史", "57"}, {"传记", "58"}, {"纪录片", "59"},
            // 频道 3：动漫
            {"热血", "60"}, {"恋爱", "61"}, {"校园", "62"}, {"搞笑", "63"}, {"机甲", "64"}, {"神魔", "65"},
            {"竞技", "66"}, {"冒险", "67"}, {"治愈", "68"}, {"百合", "69"}, {"萝莉", "70"}, {"后宫", "71"},
            {"励志", "72"}, {"泡面番", "73"}, {"国产动漫", "74"}, {"日本动漫", "75"}, {"欧美动漫", "76"},
            // 频道 4：综艺
            {"选秀", "77"}, {"情感", "78"}, {"访谈", "79"}, {"播报", "80"}, {"旅游", "81"}, {"音乐", "82"},
            {"美食", "83"}, {"纪实", "84"}, {"曲艺", "85"}, {"游戏", "86"}, {"亲子", "87"}, {"职场", "88"},
            {"脱口秀", "89"}, {"真人秀", "90"}, {"晚会", "91"},
            // 频道 5：短剧（无 type 筛选）
            {"全部", ""},
    };

    private String host = DEFAULT_HOST;

    // ==================== 生命周期 ====================

    @Override
    public void init(Context context, String extend) throws Exception {
        if (extend == null || extend.trim().isEmpty()) return;
        try {
            JSONObject j = new JSONObject(extend.trim());
            if (j.has("host")) host = j.getString("host").trim();
        } catch (Exception ignored) {
        }
        while (host.endsWith("/")) host = host.substring(0, host.length() - 1);
    }

    // ==================== 基础设施 ====================

    private void log(String msg) {
        try {
            SpiderDebug.log("[xmfyy] " + msg);
        } catch (Exception ignored) {
        }
    }

    /** GET 整页 HTML（带 UA），失败返回 null */
    private String getHtml(String url) {
        HttpURLConnection c = null;
        try {
            URL u = new URL(url);
            c = (HttpURLConnection) u.openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            int code = c.getResponseCode();
            if (code != 200) {
                log("GET " + code + " " + url);
                return null;
            }
            try (InputStream in = c.getInputStream();
                 BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
                return sb.toString();
            }
        } catch (Exception e) {
            log("GET 异常 " + url + " " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 调 /api/play-url 拿某集某线路的 m3u8 直链；失败返回 null（调用方顺延/重试）。
     * <p>
     * 【2026-12-03 关键修复】不能只凭 api 的 code=200 就当"能播"：
     * qiyi/youku/covip 走 svip.kfhhw.com 代理池，它 302 的目标随机——
     * 有时给正常爱奇艺/优酷 CDN，有时给已失效的 aibox.eu.org/110（402 Payment required），
     * 直接把这种 url 交给壳子 → 播放失败，且多源顺延根本不会触发。
     * ⇒ 这里必须实际跟随重定向把 m3u8 拉一次，校验正文确实以 #EXTM3U 开头才算成功；
     *   成功则返回【最终落地 URL】（壳子不必再跟一次 302，更稳），失败返回 null 让调用方顺延下一线路。
     *   jsm3u8/bfzym3u8 走独立域名、不经过该代理池，302 后内容正常，不受影响。
     */
    private String playUrl(int vodId, String playFrom, int index) {
        String url = host + "/api/play-url?vodId=" + vodId
                + "&playFrom=" + URLEncoder.encode(playFrom)
                + "&index=" + index;
        String purl = fetchText(url, false);   // api JSON
        if (purl == null || purl.isEmpty()) {
            log("play-url " + playFrom + " ep" + index + " 无响应");
            return null;
        }
        try {
            JSONObject j = new JSONObject(purl);
            if (j.optInt("code", -1) != 200) {
                log("play-url " + playFrom + " ep" + index + " code=" + j.optInt("code", -1) + " msg=" + j.optString("msg"));
                return null;
            }
            String m3u8 = j.optString("url", "");
            if (!m3u8.startsWith("http")) return null;

            // 跟随 302 校验 m3u8 正文；成功返回最终落地 URL，失败返回 null
            String verified = verifyM3u8(m3u8);
            if (verified == null) {
                log("play-url " + playFrom + " ep" + index + " m3u8 落地无效(非 #EXTM3U)，顺延");
                return null;
            }
            return verified;
        } catch (Exception e) {
            log("play-url 异常 " + playFrom + " ep" + index + " " + e);
            return null;
        }
    }

    /**
     * 跟随重定向拉 m3u8 正文，校验以 #EXTM3U 开头（容忍 BOM/空白）。
     *
     * @return 通过校验的最终落地 URL；失败返回 null
     */
    private String verifyM3u8(String startUrl) {
        String cur = startUrl;
        HttpURLConnection c = null;
        for (int hop = 0; hop < 6; hop++) {
            try {
                URL u = new URL(cur);
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                c.setRequestMethod("GET");
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Referer", REFERER);
                c.setRequestProperty("Accept", "*/*");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    c = null;
                    if (loc == null || loc.isEmpty()) return null;
                    cur = new URL(u, loc).toString();   // 处理相对 Location
                    continue;
                }
                if (code != 200) {
                    log("verifyM3u8 " + code + " @ " + cur.substring(0, Math.min(90, cur.length())));
                    return null;
                }
                try (InputStream in = c.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    char[] buf = new char[4096];
                    int n;
                    // 只读前若干字节足够判断
                    while ((n = br.read(buf)) > 0 && sb.length() < 8192) sb.append(buf, 0, n);
                    String head = sb.toString().replace("\uFEFF", "").trim();
                    if (head.startsWith("#EXTM3U")) return cur;
                    log("verifyM3u8 非播放列表 @ " + cur.substring(0, Math.min(90, cur.length()))
                            + " head=" + head.substring(0, Math.min(50, head.length())).replace("\n", " "));
                    return null;
                }
            } catch (Exception e) {
                log("verifyM3u8 异常 hop" + hop + " " + e);
                return null;
            } finally {
                if (c != null) { c.disconnect(); c = null; }
            }
        }
        log("verifyM3u8 重定向超过 6 跳");
        return null;
    }

    /** GET 纯文本（不跟随重定向）；失败返回 null */
    private String fetchText(String url, boolean followRedirect) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(followRedirect);
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", REFERER);
            int code = c.getResponseCode();
            if (code != 200) return null;
            try (InputStream in = c.getInputStream();
                 BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[8192];
                int n;
                while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
                return sb.toString();
            }
        } catch (Exception e) {
            log("fetchText 异常 " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static int toInt(String s, int def) {
        if (s == null) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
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

    // ==================== 首页 ====================

    @Override
    public String homeContent(boolean filter) throws Exception {
        // 凯哥要求：首页只给分类 + 筛选项，不给推荐流
        LinkedHashMap<String, List<Filter>> filters = buildFilters();
        return Result.string(classList(), filters);
    }

    private List<Class> classList() {
        List<Class> list = new ArrayList<>();
        for (Class c : CATES) list.add(c);
        return list;
    }

    /** 构造筛选器：按频道给 类型/地区/年份/排序。value 用显示名，类型维度在 categoryContent 里映射到 type ID。 */
    private LinkedHashMap<String, List<Filter>> buildFilters() {
        LinkedHashMap<String, List<Filter>> out = new LinkedHashMap<>();
        for (Class c : CATES) {
            List<Filter> dims = new ArrayList<>();
            String channel = c.getTypeId();
            if (!"5".equals(channel)) {   // 短剧无 type 筛选
                dims.add(new Filter("type", "类型", values(typeNames(channel))));
            }
            dims.add(new Filter("area", "地区", values(listOf(AREAS))));
            dims.add(new Filter("year", "年份", values(yearValues())));
            dims.add(new Filter("sort", "排序", values(listOf(SORTS))));
            out.put(channel, dims);
        }
        return out;
    }

    /** 「全部」+ 指定名集合 → List<Value>（全部 的 v 为空串，选中即不限） */
    private static List<Filter.Value> values(List<String> names) {
        List<Filter.Value> l = new ArrayList<>();
        l.add(new Filter.Value("全部", ""));
        for (String n : names) {
            if (n == null || n.isEmpty()) continue;
            l.add(new Filter.Value(n, n));
        }
        return l;
    }

    /** 某频道的类型名集合（供筛选下拉） */
    private List<String> typeNames(String channel) {
        List<String> names = new ArrayList<>();
        for (String[] t : TYPES) {
            if (t[1].isEmpty()) continue;
            if (typeChannel(t[1]).equals(channel)) names.add(t[0]);
        }
        return names;
    }

    /** type ID -> 频道（ID 区间）：2→43-59；3→60-76；4→77-91；其余归 1 */
    private static String typeChannel(String id) {
        int n;
        try {
            n = Integer.parseInt(id);
        } catch (Exception e) {
            return "1";
        }
        if (n >= 43 && n <= 59) return "2";
        if (n >= 60 && n <= 76) return "3";
        if (n >= 77 && n <= 91) return "4";
        return "1";
    }

    private static List<String> listOf(String... vals) {
        List<String> l = new ArrayList<>();
        for (String v : vals) l.add(v);
        return l;
    }

    private static List<String> yearValues() {
        List<String> l = new ArrayList<>();
        // 站点年份 2018-2026
        for (int y = 2018; y <= 2026; y++) l.add(String.valueOf(y));
        return l;
    }

    // ==================== 列表 ====================

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend)
            throws Exception {
        int channel = toInt(tid, 1);
        int page = toInt(pg, 1);

        // 默认参数
        String area = "", year = "", sort = "hot", type = "";
        if (extend != null) {
            // catvod 的 extend：key 是筛选器 key（type/area/year/sort），value 是显示名
            String v;
            if ((v = extend.get("type")) != null && !v.isEmpty()) type = typeToId(channel, v);
            if ((v = extend.get("area")) != null && !v.isEmpty()) area = v;
            if ((v = extend.get("year")) != null && !v.isEmpty()) year = v;
            if ((v = extend.get("sort")) != null && !v.isEmpty()) sort = v;
        }

        String url = host + "/filter?channel=" + channel
                + "&type=" + URLEncoder.encode(type, "UTF-8")
                + "&area=" + URLEncoder.encode(area, "UTF-8")
                + "&year=" + URLEncoder.encode(year, "UTF-8")
                + "&sort=" + sort
                + "&page=" + page;
        log("category ch=" + channel + " p=" + page + " type=" + type + " area=" + area + " year=" + year + " sort=" + sort);

        String html = getHtml(url);
        List<Vod> list = new ArrayList<>();
        int total = 0;
        if (html != null) {
            // data-totalpages
            total = dataAttrInt(html, "data-totalpages");
            for (Vod v : parseVodCards(html)) list.add(v);
        }

        // 有结果但请求页超总页数 → 视为末页
        int last = total > 0 ? total : page;
        int limit = PAGE_SIZE;
        log("category 结果 n=" + list.size() + " totalpages=" + total);
        return Result.get().vod(list).page(page, last, limit, page * limit).string();
    }

    /** 显示类型名 -> 当前频道的 type 数字 ID（找不到返回 ""=全部） */
    private String typeToId(int channel, String name) {
        String ch = String.valueOf(channel);
        for (String[] t : TYPES) {
            if (t[1].isEmpty()) continue;
            if (typeChannel(t[1]).equals(ch) && t[0].equals(name)) return t[1];
        }
        return "";
    }

    /** 解析列表页 vod-card → Vod（id/名/封面/副题/集数）。search 页复用。 */
    private List<Vod> parseVodCards(String html) {
        List<Vod> list = new ArrayList<>();
        // 用 col-4 分块，每块一个作品
        String[] blocks = html.split("<div class=\"col-4");
        for (String b : blocks) {
            if (b.indexOf("vod-card") < 0) continue;
            Integer id = matchInt(b, "href=\"/detail/(\\d+)\\.html\"");
            if (id == null) continue;
            String title = matchGroup(b, "class=\"vod-title[^\"]*\"[^>]*>\\s*([^<]+?)\\s*<");
            String sub = matchGroup(b, "class=\"vod-subtitle[^\"]*\"[^>]*>\\s*([^<]+?)\\s*<");
            String badge = matchGroup(b, "class=\"vod-badge[^\"]*\"[^>]*>\\s*([^<]+?)\\s*<");
            String pic = matchGroup(b, "<img[^>]*src=\"([^\"]*)\"");

            Vod v = new Vod();
            v.setVodId(id.toString());
            v.setVodName(clean(title));
            v.setVodPic(pic);
            v.setVodRemarks(clean(sub));
            v.setTypeName(badge);
            list.add(v);
        }
        return list;
    }

    // ==================== 详情 ====================

    @Override
    public String detailContent(List<String> ids) throws Exception {
        if (ids == null || ids.isEmpty()) return "";
        String id = ids.get(0).trim();
        log("detail id=" + id);
        String html = getHtml(host + "/detail/" + id + ".html");
        if (html == null) return "";

        // JSON-LD：name/description/image/year/actor/director
        JSONObject ld = firstJsonLd(html);
        Vod v = new Vod();
        v.setVodId(id);
        v.setVodName(ld.optString("name", ""));
        v.setVodPic(ld.optString("image", ""));
        v.setVodYear(ld.optString("datePublished", "").substring(0, Math.min(4, ld.optString("datePublished", "").length())));
        JSONArray actorArr = ld.optJSONArray("actor");
        if (actorArr != null) {
            List<String> actors = new ArrayList<>();
            for (int i = 0; i < actorArr.length(); i++) {
                JSONObject a = actorArr.optJSONObject(i);
                if (a != null) actors.add(a.optString("name", ""));
            }
            if (!actors.isEmpty()) v.setVodActor(join(actors, " "));
        }
        v.setVodContent(clean(ld.optString("description", "")));

        // 选集：5 个 source-panel，每个 panel 内一组 episode-btn（/vodplay/{id}-{key}-{idx}.html）
        // 占位符：第1段 vodId，第2段 playFrom，第3段 index；第4段(可选) 本线路显示名
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        String[] panels = html.split("<div class=\"source-panel\"");
        for (String p : panels) {
            String key = matchGroup(p, "id=\"source-\\d+\"\\s+data-key=\"([a-z0-9]+)\"");
            if (key == null || key.isEmpty()) {
                // data-key 可能换行，退化：从选集 href 提取 key
                String hk = matchGroup(p, "href=\"/vodplay/\\d+-([a-z0-9]+)-\\d+\\.html\"");
                if (hk == null || hk.isEmpty()) continue;
                key = hk;
            }
            // 该 panel 内所有选集
            List<String> eps = new ArrayList<>();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("href=\"/vodplay/" + java.util.regex.Pattern.quote(id) + "-" + java.util.regex.Pattern.quote(key) + "-(\\d+)\\.html\"[^>]*>\\s*([^<]+?)\\s*</a>")
                    .matcher(p);
            while (m.find()) {
                int idx = Integer.parseInt(m.group(1));
                String epName = clean(m.group(2));
                if (epName.isEmpty()) epName = "第" + idx + "集";
                eps.add(epName + "$" + id + "@" + key + "@" + idx + "@" + lineName(key));
            }
            if (eps.isEmpty()) continue;
            fromList.add(lineName(key));
            urlList.add(join(eps, "#"));
        }

        if (!fromList.isEmpty()) {
            v.setVodPlayFrom(join(fromList, "$$$"));
            v.setVodPlayUrl(join(urlList, "$$$"));
        }
        log("detail 线路=" + fromList.size() + " (" + join(fromList, "/") + ") 首线路集数="
                + (urlList.isEmpty() ? 0 : urlList.get(0).split("#").length));
        return Result.get().vod(v).string();
    }

    /** data-key → 线路中文显示名（凯哥指定的 5 条） */
    private String lineName(String key) {
        switch (key) {
            case "qiyi":     return "爱奇艺";
            case "youku":    return "优酷";
            case "covip":    return "自建线路";
            case "jsm3u8":   return "急速线路";
            case "bfzym3u8": return "普通线路二";
            default:         return key;
        }
    }

    /** 线路解析优先级：爱奇艺 → 优酷 → 自建 → 急速(加密) → 普通二(当前502兜底) */
    private static final String[] LINE_ORDER = {"qiyi", "youku", "covip", "jsm3u8", "bfzym3u8"};

    // ==================== 搜索 ====================

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        if (key == null || key.trim().isEmpty())
            return Result.get().vod(new ArrayList<Vod>()).string();
        key = key.trim();
        String url = host + "/search?keyword=" + URLEncoder.encode(key, "UTF-8");
        log("search " + key);
        String html = getHtml(url);
        List<Vod> list = html == null ? new ArrayList<Vod>() : parseVodCards(html);
        log("search 结果 n=" + list.size());
        // 搜索不分页，固定第 1 页
        return Result.get().vod(list).page(1, 1, PAGE_SIZE, list.isEmpty() ? 0 : PAGE_SIZE).string();
    }

    // ==================== 播放 ====================

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        if (id == null || id.trim().isEmpty()) return Result.error("播放地址为空");
        String pid = id.trim();
        if (pid.startsWith("http")) {
            // 已是直链：直接给壳子播，不走解析
            Result r = Result.get().url(pid).parse(0);
            if (pid.toLowerCase().contains("m3u8")) r.m3u8();
            return r.string();
        }

        // 占位符: 第2段 playFrom，第3段 index（见 detailContent）
        String[] a = pid.split("@");
        if (a.length < 3 || a[0].isEmpty()) return Result.error("播放信息不完整");
        int vodId;
        try {
            vodId = Integer.parseInt(a[0].trim());
        } catch (Exception e) {
            return Result.error("vodId 非法: " + a[0]);
        }
        String pFrom = a[1].trim();
        int index = toInt(a[2], 1);

        // 该线路优先，其余顺延（LINE_ORDER 排序；失败自动换下一源）
        List<String> ordered = new ArrayList<>();
        ordered.add(pFrom);
        for (String k : LINE_ORDER) if (!k.equals(pFrom)) ordered.add(k);

        String lastErr = "";
        for (String line : ordered) {
            // 同一源重试 1 次（/api 有抖动）
            for (int attempt = 0; attempt < 2; attempt++) {
                String m3u8 = playUrl(vodId, line, index);
                if (m3u8 != null) {
                    log("play vod=" + vodId + " ep=" + index + " 线路=" + line + " → "
                            + m3u8.substring(0, Math.min(80, m3u8.length())));
                    Result r = Result.get().url(m3u8).parse(0).m3u8()
                            .header(map("Referer", REFERER, "User-Agent", UA));
                    return r.string();
                }
                lastErr = "线路" + line + " ep" + index + " 无有效地址";
            }
        }

        // 保底：全部直解失败，把「该集的播放页 URL」交回壳子，parse=1 让壳子自己嗅探真实地址。
        // 用优先线路 pFrom 的播放页（/vodplay/{id}-{line}-{ep}.html）；壳子能渲染该页时即可起播。
        String playPage = host + "/vodplay/" + vodId + "-" + pFrom + "-" + index + ".html";
        log("play vod=" + vodId + " ep=" + index + " 直解全失败(" + lastErr
                + ")，回退播放页 parse=1 → " + playPage);
        return Result.get().url(playPage).parse(1).string();
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    // ==================== 解析工具（正则/JSON-LD） ====================

    private static int dataAttrInt(String html, String attr) {
        String v = matchGroup(html, attr + "=\"(\\d+)\"");
        if (v == null || v.isEmpty()) return 0;
        try {
            return Integer.parseInt(v);
        } catch (Exception e) {
            return 0;
        }
    }

    /** 返回第一个 group(1) 的字符串；无匹配返回 null */
    private static String matchGroup(String s, String regex) {
        if (s == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.DOTALL).matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    /** 返回第一个 group(1) 的整数；无匹配返回 null */
    private static Integer matchInt(String s, String regex) {
        String g = matchGroup(s, regex);
        if (g == null) return null;
        try {
            return Integer.parseInt(g.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 取第一个 application/ld+json 里的 TVSeries/Movie 对象（@graph 或扁平） */
    private JSONObject firstJsonLd(String html) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<script[^>]*type=\"application/ld\\+json\"[^>]*>(.*?)</script>", java.util.regex.Pattern.DOTALL)
                    .matcher(html);
            if (!m.find()) return new JSONObject();
            JSONArray arr = new JSONArray(m.group(1).trim());
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (o instanceof JSONObject) {
                    JSONObject jo = (JSONObject) o;
                    if (jo.has("@graph")) {
                        JSONArray g = jo.optJSONArray("@graph");
                        if (g != null) {
                            for (int j = 0; j < g.length(); j++) {
                                JSONObject it = g.optJSONObject(j);
                                if (it != null && ("TVSeries".equals(it.optString("@type"))
                                        || "Movie".equals(it.optString("@type"))
                                        || "TVSeason".equals(it.optString("@type")))) return it;
                            }
                        }
                    }
                    return jo;
                }
            }
        } catch (Exception ignored) {
        }
        return new JSONObject();
    }

    /** 去掉 HTML 标签并压空白 */
    private static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
    }
}
