package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.bean.Class;
import com.github.catvod.bean.Filter;
import com.github.catvod.bean.Result;
import com.github.catvod.bean.Vod;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Util;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 如意展示 + Wsyzy 多源兜底合并站点：
 * 首页/分类/搜索/详情主线路走如意资源 cj.rycjapi.com（只取 rym3u8 线路）；
 * 详情后台渐进补 Wsyzy 多源线路（无双+6副源）兜底，展示源线路默认第一。
 */
public class RuYiWsyzy extends Spider {

    private static final String MAIN_API = "https://cj.rytvapi.com/api.php/provide/vod/from/rym3u8";
    // ---- 详情二次刷新补线路（b6 壳子协议，只在本类实现，不动 Wsyzy.java）----
    // 壳子支持时：详情只带主线路先返回，vod 对象带 "b6_progressive":"<token>"，
    // 副源后台并行收集，壳子轮询 progressiveLines(token) 取增量组：
    // {"done":bool,"vod_play_from":"组A$$$组B","vod_play_url":"...$$$..."}（只含新增组）。
    // 壳子不支持时退回现状：走 wsyzy.detailContent 等齐副源（4.5s 截止）一次性返回。
    // 主源接口与 Wsyzy 相同（jjzyapi）；副源列表与 Wsyzy 内置 SOURCES 保持一致自带一份，
    // 配置 ext 的 sources 在 init 里同步解析（与 Wsyzy.init 同格式），两边副源一致。
    private static final String WSZY_MAIN_API = "http://caiji.jjzyapi.com/api.php/provide/vod";
    private static final int PROGRESSIVE_PAGE_TIMEOUT_MS = 4500;
    private static final int PROGRESSIVE_MAX_PAGES = 4;
    // 单个副源搜索总时限：慢源（如备暴风逐页超时）到点即放弃，不拖轮询 done；
    // 第一页超时/失败更直接放弃该源，不再等后续页、不查 3-4 页
    private static final long PROGRESSIVE_SRC_TIMEOUT_MS = 6000;
    // 后台收集安全截止：超过则 progressiveLines 报 done=true，慢源放弃（正常远早于此完成）
    private static final long PROGRESSIVE_DEADLINE_MS = 30000;
    // session 保留时长：done 后仍保留，迟到的轮询还能取走增量；过期清理防泄漏
    private static final long PROGRESSIVE_KEEP_MS = 120000;
    // 静态注册表：壳子可能用新实例调 progressiveLines，不能绑实例字段
    private static final ConcurrentHashMap<String, ProgressiveSession> PROGRESSIVE_SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicLong PROGRESSIVE_SEQ = new AtomicLong();
    private static volatile Boolean progressiveSupportedCache = null;

    private enum SearchMode { PROVIDE_VOD, SUGGEST, APIJSON_DETAIL }

    private static final ExtraSource[] PROGRESSIVE_SOURCES = {
            new ExtraSource("备无双", WSZY_MAIN_API, SearchMode.PROVIDE_VOD),
            new ExtraSource("备芒果", "https://caiji.mgzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备巨浪", "https://api.juliang.live/api/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备电影天堂", "https://api.dyttcj.com/api.php/provide/vod/from/dyttm3u8", SearchMode.PROVIDE_VOD),
            new ExtraSource("备1080资源", "https://api.yyzy-tv.vip/inc/apijson.php", SearchMode.PROVIDE_VOD),
            new ExtraSource("备暴风", "https://bfzyapi.com/api.php/provide/vod", SearchMode.PROVIDE_VOD),
            new ExtraSource("备红牛", "https://www.hongniuzy2.com/api.php/provide/vod/from/hnm3u8", SearchMode.PROVIDE_VOD),
    };
    // 必须在 PROGRESSIVE_SOURCES 之后声明，否则静态初始化先拿到 null
    private static volatile ExtraSource[] progressiveSources = PROGRESSIVE_SOURCES;

    // ---- 谁排第一谁做主线路（b6 壳子协议）----
    // 壳子在 detailContent 前反射调用 b6SetFlagOrder(json)，json 为用户自定义线路名顺序
    // 数组，如 ["备暴风","rym3u8"] 或 ["[备暴风]bfzym3u8","rym3u8"]（壳子存的实际线路名）。
    // 排第一的源做主搜索/详情先返回，其余源（含原主源 rym3u8）后台渐进补；
    // 排第一的源没匹配/失败自动退下一家做主。没传顺序（别的壳子）退回 rym3u8 主源现有行为。
    // 静态字段：壳子 JarLoader 虽按 siteKey 缓存实例，但设置与详情未必同一实例，
    // 静态保存最稳妥；壳子每次详情前都会调用，空数组即清除，不留过期顺序。
    private static volatile List<String> flagOrder = new ArrayList<>();
    // 原主源也包装成一个源参与排序：label 即其线路名 rym3u8，线路不加 [label] 前缀
    private static final ExtraSource MAIN_SOURCE =
            new ExtraSource("rym3u8", MAIN_API, SearchMode.PROVIDE_VOD, "", true);

    private static class ExtraSource {
        final String label;
        final String baseUrl;
        final SearchMode mode;
        final String detailPath;
        final boolean main;

        ExtraSource(String label, String baseUrl, SearchMode mode) {
            this(label, baseUrl, mode, "");
        }

        ExtraSource(String label, String baseUrl, SearchMode mode, String detailPath) {
            this(label, baseUrl, mode, detailPath, false);
        }

        ExtraSource(String label, String baseUrl, SearchMode mode, String detailPath, boolean main) {
            this.label = label;
            this.baseUrl = baseUrl;
            this.mode = mode;
            this.detailPath = detailPath == null ? "" : detailPath;
            this.main = main;
        }
    }

    private static class ExtraResult {
        final String label;
        final List<String[]> lines;
        final JSONObject vod;
        ExtraResult(String label, List<String[]> lines, JSONObject vod) {
            this.label = label; this.lines = lines; this.vod = vod;
        }
    }

    // 按 flag 顺序选出的主源及其线路，background 为排在其后、后台渐进补的源
    private static class Winner {
        final ExtraSource src;
        final JSONObject item;
        final List<String[]> lines;
        final List<ExtraSource> background;
        final String title;
        final String year;
        final String typeName;
        Winner(ExtraSource src, JSONObject item, List<String[]> lines, List<ExtraSource> background,
               String title, String year, String typeName) {
            this.src = src; this.item = item; this.lines = lines; this.background = background;
            this.title = title; this.year = year; this.typeName = typeName;
        }
    }

    // 一次渐进详情的后台收集状态；pending/remaining 读写都持 session 锁，
    // 保证「取走增量」与「报 done」之间不丢已完成组（先入队再减 remaining，且同锁）。
    private static class ProgressiveSession {
        final String token;
        final String title;
        final long createdAt;
        final int total;
        int remaining;
        final List<String[]> pending = new ArrayList<>();
        ExecutorService pool;
        // 主源在后台补时按已知 id 直取详情，不再按片名搜索（精确匹配可能搜不到）
        String mainMatchId;

        ProgressiveSession(String token, String title, int total) {
            this.token = token;
            this.title = title;
            this.createdAt = System.currentTimeMillis();
            this.total = total;
            this.remaining = total;
        }
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        // ext 可加采集副源，格式同 Wsyzy.init
        progressiveSources = PROGRESSIVE_SOURCES;
        if (extend == null || !extend.trim().startsWith("{")) return;
        try {
            JSONObject ext = new JSONObject(extend);
            JSONArray arr = ext.optJSONArray("sources");
            if (arr == null || arr.length() == 0) return;
            List<ExtraSource> list = new ArrayList<>();
            if (!ext.optBoolean("replaceSources", false)) list.addAll(Arrays.asList(PROGRESSIVE_SOURCES));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String label = o.optString("label", o.optString("name", "备源" + (i + 1)));
                String url = o.optString("url", o.optString("baseUrl"));
                if (url.isEmpty()) continue;
                SearchMode mode = SearchMode.PROVIDE_VOD;
                try { mode = SearchMode.valueOf(o.optString("mode", "PROVIDE_VOD").toUpperCase()); }
                catch (Exception e) {
                    SpiderDebug.log("[Wsyzy] progressive ext mode invalid label=" + label + " err=" + e.getMessage());
                }
                list.add(new ExtraSource(label, url, mode, o.optString("detailPath")));
            }
            progressiveSources = list.toArray(new ExtraSource[0]);
            SpiderDebug.log("[Wsyzy] progressive sources=" + progressiveSources.length + " (ext appended)");
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive ext parse failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            progressiveSources = PROGRESSIVE_SOURCES;
        }
    }


    private static final String[] BLOCK_KEYWORDS = {"伦理","三级","色情","写真","热舞","两性","擦边","成人","情色","福利","AV","av","18+"};
    private static boolean isBlocked(String n){ if(n==null) return false; for(String k:BLOCK_KEYWORDS) if(n.contains(k)) return true; return false; }
    private static Vod toVod(JSONObject it){ Vod v=new Vod(); v.setVodId(it.optString("vod_id")); v.setVodName(it.optString("vod_name")); v.setVodPic(it.optString("vod_pic")); v.setVodRemarks(it.optString("vod_remarks")); v.setVodYear(it.optString("vod_year")); return v; }

    @Override
    public String homeContent(boolean filter) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=list"));
        JSONArray arr = root.optJSONArray("class");
        List<Class> classes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (arr != null) for (int i=0;i<arr.length();i++){
            JSONObject c=arr.getJSONObject(i);
            if (c.optInt("type_pid",0)==0) continue;
            String name=c.optString("type_name");
            if (isBlocked(name)) continue;
            classes.add(new Class(c.optString("type_id"), name)); names.add(name);
        }
        // 国产剧置顶，其余保持原序
        for (int i=0;i<names.size();i++) if ("国产剧".equals(names.get(i)) && i>0){ classes.add(0,classes.remove(i)); names.add(0,names.remove(i)); break; }
        JSONArray list=root.optJSONArray("list");
        List<Vod> vods=new ArrayList<>();
        if(list!=null) for(int i=0;i<list.length();i++){ JSONObject it=list.getJSONObject(i); if(!isBlocked(it.optString("vod_name")) && !isBlocked(it.optString("type_name"))) vods.add(toVod(it)); }
        return Result.get().classes(classes).vod(vods).string();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String,String> extend) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=videolist&t="+tid+"&pg="+pg));
        JSONArray list=root.optJSONArray("list"); List<Vod> vods=new ArrayList<>();
        if(list!=null) for(int i=0;i<list.length();i++){ JSONObject it=list.getJSONObject(i); if(!isBlocked(it.optString("vod_name"))) vods.add(toVod(it)); }
        return Result.get().page(root.optInt("page",1),root.optInt("pagecount",1),root.optInt("limit",20),root.optInt("total",vods.size())).vod(vods).string();
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=videolist&wd="+URLEncoder.encode(key,"UTF-8")));
        JSONArray list=root.optJSONArray("list"); List<Vod> vods=new ArrayList<>();
        if(list!=null) for(int i=0;i<list.length();i++){ JSONObject it=list.getJSONObject(i); if(!isBlocked(it.optString("vod_name"))) vods.add(toVod(it)); }
        return Result.get().vod(vods).string();
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        String id = ids.get(0);
        JSONObject item = fetchMainItem(id);
        if (item == null) return Result.get().string();
        String title=item.optString("vod_name"), year=item.optString("vod_year"), typeName=item.optString("type_name");
        List<ExtraSource> ordered = orderedSources(flagOrder);
        Winner winner = findWinner(title, year, typeName, ordered, id, item);
        if (winner == null) {
            // 主源无直链且副源全无匹配：返回如意详情原样
            List<String[]> lines = mainLines(item);
            winner = new Winner(MAIN_SOURCE, item, lines, new ArrayList<ExtraSource>(), title, year, typeName);
        }
        String detail = buildWinnerDetail(winner, id);
        SpiderDebug.log("[如意] detail title="+title+" main="+winner.src.label+" bg="+sourceLabels(winner.background));
        return detail != null ? detail : Result.get().string();
    }

    public void b6SetFlagOrder(String json) {
        try {
            List<String> names = new ArrayList<>();
            if (json != null && !json.trim().isEmpty()) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    String name = arr.optString(i).trim();
                    if (!name.isEmpty() && !names.contains(name)) names.add(name);
                }
            }
            flagOrder = names;
            SpiderDebug.log("[如意] flag order=" + names);
        } catch (Throwable e) {
            SpiderDebug.log("[如意] flag order parse failed json=" + json + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + " keep=" + flagOrder);
        }
    }

    // 按 flag 顺序排源：排过的按顺序在前，未排过的保持原相对顺序（主源、副源列表序）追加。
    // 无顺序时原样返回（主源第一），即现有行为。
    private static List<ExtraSource> orderedSources(List<String> order) {
        List<ExtraSource> all = new ArrayList<>();
        all.add(MAIN_SOURCE);
        all.addAll(Arrays.asList(progressiveSources));
        if (order == null || order.isEmpty()) return all;
        final Map<ExtraSource, Integer> rank = new HashMap<>();
        for (ExtraSource src : all) {
            int r = Integer.MAX_VALUE;
            for (int i = 0; i < order.size(); i++) {
                if (nameMatchesSource(order.get(i), src)) { r = i; break; }
            }
            rank.put(src, r);
        }
        // Collections.sort 稳定排序；不用 List.sort/Comparator.comparingInt（API 24+，Android 6 没有）
        Collections.sort(all, new Comparator<ExtraSource>() {
            @Override
            public int compare(ExtraSource a, ExtraSource b) {
                int ra = rank.get(a), rb = rank.get(b);
                return ra < rb ? -1 : (ra == rb ? 0 : 1);
            }
        });
        return all;
    }

    // 线路名 -> 源：[备暴风]bfzym3u8 / 备暴风 都对应副源 label；
    // 裸线路名（rym3u8 等主源原始组名）对应主源，与 vod_play_from 返回名称一致。
    private static boolean nameMatchesSource(String name, ExtraSource src) {
        if (name == null) return false;
        String n = name.trim();
        if (n.startsWith("[")) {
            int end = n.indexOf(']');
            if (end > 1) return !src.main && src.label.equals(n.substring(1, end).trim());
            return false;
        }
        if (src.main) return !isExtraLabel(n);
        return src.label.equals(n);
    }

    private static boolean isExtraLabel(String name) {
        for (ExtraSource src : progressiveSources) if (src.label.equals(name)) return true;
        return false;
    }

    private static List<ExtraSource> sourcesAfterMain(List<ExtraSource> ordered) {
        List<ExtraSource> out = new ArrayList<>();
        boolean after = false;
        for (ExtraSource src : ordered) {
            if (after) out.add(src);
            if (src.main) after = true;
        }
        return out;
    }

    private static String sourceLabels(List<ExtraSource> srcs) {
        StringBuilder sb = new StringBuilder();
        for (ExtraSource src : srcs) {
            if (sb.length() > 0) sb.append(',');
            sb.append(src.label);
        }
        return sb.toString();
    }

    public String progressiveLines(String token) {
        try {
            cleanupProgressiveSessions();
            ProgressiveSession session = token == null ? null : PROGRESSIVE_SESSIONS.get(token);
            if (session == null) {
                SpiderDebug.log("[Wsyzy] progressive poll unknown token=" + token + " done=true");
                return progressiveJson(true, new ArrayList<String[]>());
            }
            List<String[]> drained;
            boolean done;
            int remaining;
            synchronized (session) {
                drained = new ArrayList<>(session.pending);
                session.pending.clear();
                remaining = session.remaining;
                done = remaining <= 0
                        || System.currentTimeMillis() - session.createdAt > PROGRESSIVE_DEADLINE_MS;
            }
            if (done && remaining > 0) {
                SpiderDebug.log("[Wsyzy] progressive deadline token=" + token + " title=" + session.title
                        + " remaining=" + remaining + "/" + session.total + " done=true");
                ExecutorService pool = session.pool;
                if (pool != null) pool.shutdownNow();
            }
            SpiderDebug.log("[Wsyzy] progressive poll token=" + token + " title=" + session.title
                    + " groups=" + drained.size() + " remaining=" + remaining + "/" + session.total
                    + " done=" + done);
            return progressiveJson(done, drained);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive poll failed token=" + token + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return "{\"done\":true,\"vod_play_from\":\"\",\"vod_play_url\":\"\"}";
        }
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return Result.get().parse(0).url(id).string();
    }

    // 反射探测壳子支持：运行时 Spider 基类（壳子的类）有 b6ProgressiveSupported 且返回 true。
    // jar 编译期基类没有此方法，故不能直接调用；别的壳子没有此方法 -> false，退回等齐模式。
    // 只查父类链不查自身，避免本类同名方法误报。结果缓存（壳子进程内不变）。
    private boolean progressiveSupported() {
        Boolean cached = progressiveSupportedCache;
        if (cached != null) return cached;
        boolean supported = false;
        try {
            java.lang.Class<?> cls = getClass().getSuperclass();
            while (cls != null && !supported) {
                try {
                    Method m = cls.getDeclaredMethod("b6ProgressiveSupported");
                    m.setAccessible(true);
                    Object ret = Modifier.isStatic(m.getModifiers()) ? m.invoke(null) : m.invoke(this);
                    supported = Boolean.TRUE.equals(ret);
                    SpiderDebug.log("[Wsyzy] progressive probe " + cls.getName()
                            + ".b6ProgressiveSupported()=" + ret);
                } catch (NoSuchMethodException e) {
                    cls = cls.getSuperclass();
                }
            }
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive probe failed err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            supported = false;
        }
        SpiderDebug.log("[Wsyzy] progressive supported=" + supported);
        progressiveSupportedCache = supported;
        return supported;
    }

    // 按 flag 顺序依次试源选主：排第一的源先做主搜索/详情，没匹配/失败退下一家。
    // matchId 为 null（并行阶段主源匹配未出）时试到主源就停，返回 null 交主线程走主源路径；
    // 调用方在主源确无匹配后再用 sourcesAfterMain 补试主源之后的源。
    private Winner findWinner(String title, String year, String typeName,
                              List<ExtraSource> ordered, String matchId, JSONObject mainItem) {
        for (int i = 0; i < ordered.size(); i++) {
            ExtraSource src = ordered.get(i);
            List<ExtraSource> background = new ArrayList<>(ordered.subList(i + 1, ordered.size()));
            if (src.main) {
                if (matchId == null) {
                    SpiderDebug.log("[如意] flag order main src=rym3u8 deferred (match pending) title=" + title);
                    return null;
                }
                JSONObject item = mainItem != null ? mainItem : fetchMainItem(matchId);
                List<String[]> lines = item == null ? new ArrayList<String[]>() : mainLines(item);
                if (lines.isEmpty()) {
                    SpiderDebug.log("[如意] flag order src=rym3u8 no lines title=" + title + " next");
                    continue;
                }
                SpiderDebug.log("[如意] flag order main src=rym3u8 title=" + title + " lines=" + lines.size());
                return new Winner(src, item, lines, background, title,
                        item.optString("vod_year").isEmpty() ? year : item.optString("vod_year"),
                        item.optString("type_name").isEmpty() ? typeName : item.optString("type_name"));
            }
            ExtraResult r = searchExtra(src, title, year, typeName);
            if (r == null || r.lines.isEmpty()) {
                SpiderDebug.log("[如意] flag order src=" + src.label + " no match title=" + title + " next");
                continue;
            }
            JSONObject item = r.vod;
            SpiderDebug.log("[如意] flag order main src=" + src.label + " title=" + title
                    + " lines=" + r.lines.size() + " background=" + sourceLabels(background));
            return new Winner(src, item, r.lines, background, title,
                    item == null || item.optString("vod_year").isEmpty() ? year : item.optString("vod_year"),
                    item == null || item.optString("type_name").isEmpty() ? typeName : item.optString("type_name"));
        }
        SpiderDebug.log("[如意] flag order no winner title=" + title + " candidates=" + sourceLabels(ordered));
        return null;
    }

    private JSONObject fetchMainItem(String matchId) {
        try {
            JSONObject root = new JSONObject(OkHttp.string(MAIN_API + "?ac=detail&ids=" + matchId));
            JSONArray list = root.optJSONArray("list");
            if (list == null || list.length() == 0) {
                SpiderDebug.log("[Wsyzy] progressive main empty id=" + matchId);
                return null;
            }
            return list.getJSONObject(0);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive main fetch failed id=" + matchId + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private static List<String[]> mainLines(JSONObject item) {
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        splitPlayLines(item.optString("vod_play_from"), item.optString("vod_play_url"), fromList, urlList, null);
        List<String[]> lines = new ArrayList<>();
        for (int i = 0; i < fromList.size(); i++) lines.add(new String[]{fromList.get(i), urlList.get(i)});
        return lines;
    }

    // 渐进详情：自取主源详情只带主线路返回，副源后台收集。任何失败返回 null，调用方退回 wsyzy 等齐。
    // backgroundOverride 非 null 时只补这些源（flag 顺序下排在主源之后的源），可为空（主线路单独返回）。
    private String tryProgressiveDetail(String matchId, List<ExtraSource> backgroundOverride) {
        if (!progressiveSupported()) return null;
        try {
            List<ExtraSource> background = backgroundOverride != null
                    ? backgroundOverride : Arrays.asList(progressiveSources);
            if (backgroundOverride == null && background.isEmpty()) {
                SpiderDebug.log("[Wsyzy] progressive no extra sources id=" + matchId);
                return null;
            }
            JSONObject item = fetchMainItem(matchId);
            if (item == null) return null;
            List<String[]> lines = mainLines(item);
            if (lines.isEmpty()) {
                SpiderDebug.log("[Wsyzy] progressive main no direct lines id=" + matchId
                        + " title=" + item.optString("vod_name"));
                return null;
            }
            Winner winner = new Winner(MAIN_SOURCE, item, lines, background,
                    item.optString("vod_name"), item.optString("vod_year"), item.optString("type_name"));
            return buildWinnerDetail(winner, matchId);
        } catch (Throwable e) {
            SpiderDebug.log("[Wsyzy] progressive detail failed id=" + matchId + " err="
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // 主源线路先返回，其余源后台渐进补（壳子不支持渐进时同步等齐 4.5s 一次性返回）。
    // vod_id 优先用主源 matchId，避免换主源后历史/收藏按 vod_id 分裂。
    private String buildWinnerDetail(Winner winner, String matchId) {
        try {
            List<String[]> allLines = new ArrayList<>(winner.lines);
            String token = null;
            if (!winner.background.isEmpty()) {
                ExtraSource[] bg = winner.background.toArray(new ExtraSource[0]);
                if (progressiveSupported()) {
                    token = startProgressive(bg, winner.title, winner.year, winner.typeName, matchId);
                } else {
                    allLines.addAll(collectSync(bg, winner.title, winner.year, winner.typeName, matchId));
                }
            }
            JSONObject item = winner.item;
            List<String> fromList = new ArrayList<>();
            List<String> urlList = new ArrayList<>();
            for (String[] pair : allLines) { fromList.add(pair[0]); urlList.add(pair[1]); }
            JSONObject vod = new JSONObject();
            vod.put("vod_id", matchId != null ? matchId : (item == null ? "" : item.optString("vod_id")));
            vod.put("vod_name", item == null || item.optString("vod_name").isEmpty()
                    ? winner.title : item.optString("vod_name"));
            vod.put("vod_pic", item == null ? "" : item.optString("vod_pic"));
            vod.put("type_name", item == null ? winner.typeName : item.optString("type_name"));
            vod.put("vod_year", item == null ? winner.year : item.optString("vod_year"));
            vod.put("vod_area", item == null ? "" : item.optString("vod_area"));
            vod.put("vod_director", item == null ? "" : item.optString("vod_director"));
            vod.put("vod_actor", item == null ? "" : item.optString("vod_actor"));
            vod.put("vod_remarks", item == null ? "" : item.optString("vod_remarks"));
            vod.put("vod_content", item == null ? "" : item.optString("vod_content"));
            vod.put("vod_play_from", joinGroups(fromList));
            vod.put("vod_play_url", joinGroups(urlList));
            if (token != null) vod.put("b6_progressive", token);
            JSONObject result = new JSONObject();
            result.put("list", new JSONArray().put(vod));
            result.put("parse", 0);
            SpiderDebug.log("[Wsyzy] progressive detail title=" + winner.title + " main src=" + winner.src.label
                    + " mainLines=" + winner.lines.size() + " totalLines=" + allLines.size()
                    + " background=" + sourceLabels(winner.background) + " token=" + token + " via RuYiWsyzy");
            return result.toString();
        } catch (Throwable e) {
            SpiderDebug.log("[如意] flag order build detail failed main src=" + winner.src.label
                    + " title=" + winner.title + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    // 壳子不支持渐进时的等齐收集：复用后台 session，同步等到全部完成或 4.5s 截止
    private List<String[]> collectSync(ExtraSource[] srcs, String title, String year,
                                       String typeName, String matchId) {
        List<String[]> out = new ArrayList<>();
        String token = startProgressive(srcs, title, year, typeName, matchId);
        ProgressiveSession session = PROGRESSIVE_SESSIONS.get(token);
        if (session == null) return out;
        long deadline = System.currentTimeMillis() + PROGRESSIVE_PAGE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            synchronized (session) {
                out.addAll(session.pending);
                session.pending.clear();
                if (session.remaining <= 0) break;
            }
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (session) {
            out.addAll(session.pending);
            session.pending.clear();
        }
        PROGRESSIVE_SESSIONS.remove(token);
        ExecutorService pool = session.pool;
        if (pool != null) pool.shutdownNow();
        SpiderDebug.log("[如意] flag order sync collect title=" + title + " groups=" + out.size());
        return out;
    }

    // 后台并行收集副源：完成一组即入队，progressiveLines 可立即取走；不阻塞详情返回。
    private String startProgressive(final ExtraSource[] srcs, final String title,
                                    final String year, final String typeName, String matchId) {
        cleanupProgressiveSessions();
        final String token = "b6p-" + System.currentTimeMillis() + "-" + PROGRESSIVE_SEQ.incrementAndGet();
        final ProgressiveSession session = new ProgressiveSession(token, title, srcs.length);
        session.mainMatchId = matchId;
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, srcs.length));
        session.pool = pool;
        PROGRESSIVE_SESSIONS.put(token, session);
        for (final ExtraSource src : srcs) {
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    List<String[]> lines = new ArrayList<>();
                    try {
                        if (src.main && session.mainMatchId != null) {
                            // 原主源后台补：按已知 id 直取详情，线路名保持 rym3u8 原样不加前缀
                            JSONObject item = fetchMainItem(session.mainMatchId);
                            if (item != null) lines = mainLines(item);
                            SpiderDebug.log("[如意] flag order background main src=rym3u8 title=" + title
                                    + " lines=" + lines.size());
                        } else {
                            ExtraResult r = searchExtra(src, title, year, typeName);
                            if (r != null && r.lines != null) lines = r.lines;
                        }
                    } catch (Throwable e) {
                        SpiderDebug.log("[Wsyzy] progressive src failed src=" + src.label
                                + " title=" + title + " err=" + e.getClass().getSimpleName()
                                + ": " + e.getMessage());
                    }
                    int remaining;
                    synchronized (session) {
                        session.pending.addAll(lines);
                        session.remaining--;
                        remaining = session.remaining;
                    }
                    SpiderDebug.log("[Wsyzy] progressive src done src=" + src.label + " title=" + title
                            + " groups=" + lines.size() + " remaining=" + remaining + "/" + session.total
                            + " token=" + token);
                    if (remaining <= 0) {
                        ExecutorService p = session.pool;
                        if (p != null) p.shutdown();
                        SpiderDebug.log("[Wsyzy] progressive all done title=" + title + " token=" + token
                                + " cost=" + (System.currentTimeMillis() - session.createdAt) + "ms");
                    }
                }
            });
        }
        return token;
    }

    private String progressiveJson(boolean done, List<String[]> groups) throws Exception {
        List<String> fromList = new ArrayList<>();
        List<String> urlList = new ArrayList<>();
        for (String[] pair : groups) {
            fromList.add(pair[0]);
            urlList.add(pair[1]);
        }
        JSONObject obj = new JSONObject();
        obj.put("done", done);
        obj.put("vod_play_from", joinGroups(fromList));
        obj.put("vod_play_url", joinGroups(urlList));
        return obj.toString();
    }

    private static String joinGroups(List<String> groups) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < groups.size(); i++) {
            if (i > 0) sb.append("$$$");
            sb.append(groups.get(i));
        }
        return sb.toString();
    }

    private void cleanupProgressiveSessions() {
        long now = System.currentTimeMillis();
        for (ProgressiveSession session : PROGRESSIVE_SESSIONS.values()) {
            if (now - session.createdAt > PROGRESSIVE_KEEP_MS) {
                // ConcurrentHashMap.remove(key,value) 是 API 24，Android 6 用旧写法
                if (PROGRESSIVE_SESSIONS.remove(session.token) == session) {
                    ExecutorService pool = session.pool;
                    if (pool != null) pool.shutdownNow();
                    SpiderDebug.log("[Wsyzy] progressive session expired token=" + session.token
                            + " title=" + session.title);
                }
            }
        }
    }

    // 副源匹配（与 Wsyzy.searchExtra 同逻辑自带一份）：同名候选按类型一致+年份一致打分选最优，
    // PROVIDE_VOD 用 ac=detail&wd= 一次拿搜索+线路，精确条目不在第1页时并行补查后续页。
    private static ExtraResult searchExtra(ExtraSource src, String title, String year, String typeName) {
        List<String[]> out = new ArrayList<>();
        long start = System.currentTimeMillis();
        String reason = "no-exact";
        JSONObject hitVod = null;
        // 主源线路不加 [label] 前缀（保持 rym3u8 原名），副源加 [备X] 前缀
        String prefix = src.main ? null : src.label;
        try {
            String wd = URLEncoder.encode(title, "UTF-8");
            String target = normalize(title);
            String wantType = classifyType(typeName);
            if (src.mode == SearchMode.SUGGEST) {
                String suggestUrl = src.baseUrl + "/index.php/ajax/suggest.html?mid=1&wd=" + wd;
                JSONObject obj = new JSONObject(OkHttp.string(suggestUrl));
                JSONArray list = obj.optJSONArray("list");
                if (list != null) {
                    for (int j = 0; j < list.length(); j++) {
                        JSONObject it = list.getJSONObject(j);
                        if (!target.equals(normalize(it.optString("name")))) continue;
                        String detailBase = src.baseUrl + "/api.php/provide/vod" + src.detailPath;
                        JSONObject dObj = new JSONObject(OkHttp.string(detailBase + "?ac=detail&ids=" + it.optString("id")));
                        JSONArray dList = dObj.optJSONArray("list");
                        if (dList == null || dList.length() == 0) { reason = "detail-empty"; continue; }
                        JSONObject extraVod = dList.getJSONObject(0);
                        if (!typeOk(extraVod, wantType)) { reason = "type-reject:" + extraVod.optString("type_name"); continue; }
                        hitVod = extraVod;
                        addLines(out, extraVod, prefix);
                        reason = out.isEmpty() ? "lines-filtered" : "hit";
                        break;
                    }
                }
            } else {
                long deadline = start + PROGRESSIVE_SRC_TIMEOUT_MS;
                boolean[] firstPageFailed = new boolean[1];
                JSONObject best = searchExtraPages(src, wd, target, year, wantType, 1, 2, deadline, firstPageFailed);
                if (best == null && firstPageFailed[0]) {
                    // 第一页就超时/失败：该源大概率不可用，放弃，不再试 3-4 页拖尾
                    reason = "first-page-fail";
                } else if (best == null) {
                    best = searchExtraPages(src, wd, target, year, wantType, 3, PROGRESSIVE_MAX_PAGES, deadline, null);
                }
                if (best != null) {
                    if (best.optString("vod_play_url").isEmpty()) {
                        JSONObject dObj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&ids=" + best.optString("vod_id")));
                        JSONArray dList = dObj.optJSONArray("list");
                        if (dList != null && dList.length() > 0) best = dList.getJSONObject(0);
                    }
                    hitVod = best;
                    addLines(out, best, prefix);
                    reason = out.isEmpty() ? "lines-filtered" : "hit";
                }
            }
        } catch (Throwable e) {
            reason = "error:" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
        SpiderDebug.log("[Wsyzy] progressive extra src=" + src.label + " title=" + title + " lines=" + out.size()
                + " reason=" + reason + " cost=" + (System.currentTimeMillis() - start) + "ms");
        return new ExtraResult(src.label, out, hitVod);
    }

    // deadline 为该源总时限（绝对时间）；firstPageFailed 非 null 时回填第 1 页是否超时/失败，
    // 失败则放弃该源：同批后续页只收已返回的，未返回的直接取消，不再串行等满每页超时。
    private static JSONObject searchExtraPages(ExtraSource src, String wd, String target,
                                               String year, String wantType, int fromPage, int toPage,
                                               long deadline, boolean[] firstPageFailed) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, toPage - fromPage + 1));
        try {
            List<Future<JSONObject>> futures = new ArrayList<>();
            for (int pg = fromPage; pg <= toPage; pg++) {
                final int page = pg;
                futures.add(pool.submit((Callable<JSONObject>) () -> {
                    JSONObject obj = new JSONObject(OkHttp.string(src.baseUrl + "?ac=detail&wd=" + wd + "&pg=" + page));
                    return pickBest(obj.optJSONArray("list"), target, year, wantType);
                }));
            }
            JSONObject best = null;
            int bestScore = -1;
            boolean abandon = false;
            for (int i = 0; i < futures.size(); i++) {
                int page = fromPage + i;
                Future<JSONObject> f = futures.get(i);
                if (abandon && !f.isDone()) {
                    f.cancel(true);
                    continue;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    SpiderDebug.log("[Wsyzy] progressive extra src timeout src=" + src.label
                            + " page=" + page + " abandon");
                    if (page == 1 && firstPageFailed != null) firstPageFailed[0] = true;
                    break;
                }
                try {
                    JSONObject cand = f.get(Math.min(PROGRESSIVE_PAGE_TIMEOUT_MS, remain), TimeUnit.MILLISECONDS);
                    if (cand == null) continue;
                    int score = year.isEmpty() || cand.optString("vod_year").isEmpty() ? 0
                            : (year.equals(cand.optString("vod_year")) ? 10 : -10);
                    if (score > bestScore) { bestScore = score; best = cand; }
                } catch (Throwable e) {
                    SpiderDebug.log("[Wsyzy] progressive extra page fail src=" + src.label
                            + " page=" + page
                            + " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
                    if (page == 1) {
                        if (firstPageFailed != null) firstPageFailed[0] = true;
                        abandon = true;
                    }
                }
            }
            return best;
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean typeOk(JSONObject vod, String wantType) {
        if (wantType == null || wantType.isEmpty()) return true;
        String cand = classifyType(vod.optString("type_name"));
        return cand.isEmpty() || cand.equals(wantType);
    }

    private static JSONObject pickBest(JSONArray list, String target, String year, String wantType) {
        if (list == null) return null;
        JSONObject best = null;
        int bestScore = -1;
        for (int j = 0; j < list.length(); j++) {
            JSONObject it = list.optJSONObject(j);
            if (it == null || !target.equals(normalize(it.optString("vod_name")))) continue;
            if (!typeOk(it, wantType)) continue;
            int score = 0;
            String candYear = it.optString("vod_year");
            if (!year.isEmpty() && !candYear.isEmpty()) score += year.equals(candYear) ? 10 : -10;
            if (score > bestScore) { bestScore = score; best = it; }
        }
        return best;
    }

    private static void addLines(List<String[]> out, JSONObject vod, String label) {
        List<String> fromOut = new ArrayList<>();
        List<String> urlOut = new ArrayList<>();
        splitPlayLines(vod.optString("vod_play_from"), vod.optString("vod_play_url"), fromOut, urlOut, label);
        for (int k = 0; k < fromOut.size(); k++) out.add(new String[]{fromOut.get(k), urlOut.get(k)});
    }

    // 与 Wsyzy.splitPlay 同口径：只保留直链（m3u8/mp4）组，副源组名加 [label] 前缀
    private static void splitPlayLines(String playFrom, String playUrl,
                                       List<String> fromOut, List<String> urlOut, String prefix) {
        if (playFrom == null || playUrl == null) return;
        String[] fromArr = playFrom.split("\\$\\$\\$");
        String[] urlArr = playUrl.split("\\$\\$\\$");
        int n = Math.min(fromArr.length, urlArr.length);
        for (int i = 0; i < n; i++) {
            String from = fromArr[i].trim();
            String episodes = urlArr[i].trim();
            if (from.isEmpty() || episodes.isEmpty()) continue;
            String[] epArr = episodes.split("#");
            boolean hasDirectEp = false;
            for (String ep : epArr) {
                String[] parts = ep.split("\\$");
                String url = parts.length > 1 ? parts[parts.length - 1] : parts[0];
                String lower = url.toLowerCase();
                if (lower.contains(".m3u8") || lower.contains(".mp4")) { hasDirectEp = true; break; }
            }
            if (!hasDirectEp) continue;
            fromOut.add(prefix == null ? from : "[" + prefix + "]" + from);
            urlOut.add(episodes);
        }
    }

    // 片名+年份+类型在 Wsyzy 主源候选里打分选最优。
    // 狂飙教训：精确条目在候选第 2 页，只查第 1 页时「包含+同年」凑够阈值选了同名电影。
    // 故：候选翻页查全（并行）、包含匹配不给年份分永不单独达标、类型不一致直接排除。
    // 资源站 type_name -> movie/tv；判不准返回空（不排除）
    static String classifyType(String typeName) {
        if (typeName == null || typeName.isEmpty()) return "";
        if (typeName.contains("电影") || typeName.endsWith("片")) return "movie";
        if (typeName.contains("剧") || typeName.contains("综艺") || typeName.contains("动漫")
                || typeName.contains("动画") || typeName.contains("纪录") || typeName.contains("记录")) return "tv";
        return "";
    }


    static String normalize(String name) {
        if (name == null) return "";
        String s = name.trim().replaceAll("[\\s　]+", "");
        s = s.replaceAll("[（(][^（）()]*[）)]$", "");
        s = s.replaceAll("[·・:：,，.。!！?？'\"“”‘’\\-—_~～/\\\\|]+", "");
        String[] cn = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        for (int i = 0; i < cn.length; i++) s = s.replace("第" + cn[i] + "季", "第" + (i + 1) + "季");
        return s.toLowerCase();
    }

    // 自带候选搜索（与 Wsyzy 主源同一接口，videolist 带年份/类型）；详情/播放仍委托 Wsyzy 原有逻辑。
    // 第 1、2 页并行查（精确条目常被短剧挤到第 2 页），总页数更多且无精确命中时再补第 3 页。
}
