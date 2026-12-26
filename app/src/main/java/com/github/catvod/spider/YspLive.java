package com.github.catvod.spider;

import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import android.util.Base64;

/**
 * 央视频直播（ysp 移植）：do=ysp 频道表 / type=manifest 清单 / type=seg 分片。
 * 全代理：清单本机取、分片经本机回源（签名头、IPv4、403 重签），
 * 保留 ysp 的清单复用、入口缓存、并发合并、冷却与取票预算纪律。
 */
public class YspLive {

    // ---------- 频道表 ----------

    private static class Def {
        final String name;
        final String slug;
        final String channelId;
        final String livePid;
        final String defn;
        final String liveId;

        Def(String name, String slug, String channelId, String livePid, String defn, String liveId) {
            this.name = name;
            this.slug = slug;
            this.channelId = channelId;
            this.livePid = livePid;
            this.defn = defn;
            this.liveId = liveId;
        }

        String ref() {
            return "ysp-" + slug;
        }
    }

    private static final List<Def> DEFS = new ArrayList<>();
    private static final Map<String, Def> BY_SLUG = new HashMap<>();

    private static void def(String name, String slug, String channelId, String livePid) {
        def(name, slug, channelId, livePid, "fhd", null);
    }

    private static void def(String name, String slug, String channelId, String livePid, String liveId) {
        def(name, slug, channelId, livePid, "fhd", liveId);
    }

    private static void def(String name, String slug, String channelId, String livePid, String defn, String liveId) {
        Def d = new Def(name, slug, channelId, livePid, defn, liveId);
        DEFS.add(d);
        BY_SLUG.put(slug, d);
    }

    static {
        def("CCTV1综合", "cctv1", "2024078201", "600001859", "Live1717729995180256");
        def("CCTV2财经", "cctv2", "2024075401", "600001800", "Live1718261577870260");
        def("CCTV3综艺", "cctv3", "2024068501", "600001801", "Live1718261955077261");
        def("CCTV4中文国际", "cctv4", "2029797101", "600001814", "Live1718276148119264");
        def("CCTV5体育", "cctv5", "2024078401", "600001818", "Live1719474204987287");
        def("CCTV5+体育赛事", "cctv5p", "2024078001", "600001817", "Live1719473996025286");
        def("CCTV6电影", "cctv6", "2013693901", "600108442");
        def("CCTV7国防军事", "cctv7", "2024072001", "600004092", "Live1718276412224269");
        def("CCTV8电视剧", "cctv8", "2029793001", "600001803", "Live1718276458899270");
        def("CCTV9纪录", "cctv9", "2024078601", "600004078", "Live1718276503187272");
        def("CCTV10科教", "cctv10", "2024078701", "600001805", "Live1718276550002273");
        def("CCTV11戏曲", "cctv11", "2027248701", "600001806", "Live1718276603690275");
        def("CCTV12社会与法", "cctv12", "2027248801", "600001807", "Live1718276623932276");
        def("CCTV13新闻", "cctv13", "2029797201", "600001811", "Live1718276575708274");
        def("CCTV14少儿", "cctv14", "2027248901", "600001809", "Live1718276498748271");
        def("CCTV15音乐", "cctv15", "2027249001", "600001815", "Live1718276319614267");
        def("CCTV16奥林匹克", "cctv16", "2027249101", "600098637", "Live1718276256572265");
        def("CCTV16 4K", "cctv164k", "2027249301", "600099502", "Live1704966749996185");
        def("CCTV17农业农村", "cctv17", "2027249401", "600001810", "Live1718276138318263");
        def("CCTV4K超高清", "cctv4k", "2029810301", "600002264", "Live1767871224782105");
        def("CCTV8K超高清", "cctv8k", "2026774101", "600156816", "Live1688400593818102");
        def("CGTN", "cgtn", "2024181701", "600014550", "Live1719392219423280");
        def("CGTN法语", "cgtnfy", "2024181801", "600084704", "Live1719392670442283");
        def("CGTN俄语", "cgtney", "2024181901", "600084758", "Live1719392779653284");
        def("CGTN阿拉伯语", "cgtnalby", "2024182001", "600084782", "Live1719392885692285");
        def("CGTN西班牙语", "cgtnxby", "2024182101", "600084744");
        def("CGTN纪录", "cgtnwyjl", "2024182301", "600084781");
        def("CCTV风云剧场", "cctvfyjc", "2025637103", "600099658", "shd", null);
        def("CCTV第一剧场", "cctvdyjc", "2026874203", "600099655", "shd", null);
        def("CCTV怀旧剧场", "cctvhjjc", "2026874303", "600099620", "shd", null);
        def("北京卫视", "bjws", "2024052703", "600002309");
        def("江苏卫视", "jsws", "2024171103", "600002521");
        def("东方卫视", "dfws", "2024054503", "600002483");
        def("浙江卫视", "zjws", "2024054703", "600002520");
        def("湖南卫视", "hnws", "2024054803", "600002475");
        def("湖北卫视", "hbws", "2024171203", "600002508");
        def("广东卫视", "gdws", "2024060903", "600002485");
        def("广西卫视", "gxws", "2024060703", "600002509");
        def("黑龙江卫视", "hljws", "2029797003", "600002498");
        def("海南卫视", "hnws2", "2024055603", "600002506");
        def("重庆卫视", "cqws", "2024061103", "600002531");
        def("深圳卫视", "szws", "2024061303", "600002481");
        def("四川卫视", "scws", "2024061403", "600002516");
        def("河南卫视", "henanws", "2029797303", "600002525");
        def("东南卫视", "fjdnhz", "2024061503", "600002484");
        def("贵州卫视", "gzhws", "2024061603", "600002490");
        def("江西卫视", "jxws", "2024061703", "600002503");
        def("辽宁卫视", "lnws", "2024171303", "600002505");
        def("安徽卫视", "ahws", "2024171403", "600002532");
        def("河北卫视", "hbws2", "2024171503", "600002493");
        def("山东卫视", "sdws", "2029787903", "600002513");
        def("天津卫视", "tjws", "2019927003", "600152137");
        def("吉林卫视", "jlws", "2025561503", "600190405");
        def("陕西卫视", "shanxiws", "2029795103", "600190400");
        def("宁夏卫视", "nxws", "2025608503", "600190737");
        def("内蒙古卫视", "nmgws", "2025561203", "600190401");
        def("云南卫视", "ynws", "2025561303", "600190402");
        def("山西卫视", "shanxiws2", "2025560803", "600190407");
        def("青海卫视", "qhws", "2025559103", "600190406");
        def("西藏卫视", "xzws", "2025558003", "600190403");
        def("CETV1", "cetv1", "2022823801", "600171827");
        def("国学频道", "gxpd", "2029360403", "600213139");
        def("新疆卫视", "xjws", "2019927403", "600152138");
    }


    // ---------- 陕西广电 / 香港卫视（官网动态源，同一代理） ----------
    private static class Extra {
        final String name; final String slug; final String group; final String key;
        Extra(String name, String slug, String group, String key) {
            this.name = name; this.slug = slug; this.group = group; this.key = key;
        }
    }
    private static final List<Extra> EXTRAS = new ArrayList<>();
    private static final Map<String, Extra> EXTRA_BY_SLUG = new HashMap<>();
    private static void extra(String name, String slug, String group, String key) {
        Extra e = new Extra(name, slug, group, key);
        EXTRAS.add(e); EXTRA_BY_SLUG.put(slug, e);
    }
    static {
        // 陕西卫视已在央卫视组（央视频源）；这里补陕西广电其余七路官网频道
        extra("陕西新闻资讯频道", "sx-news", "陕西", "1");
        extra("陕西都市青春频道", "sx-urban", "陕西", "2");
        extra("陕西银龄频道", "sx-silver", "陕西", "3");
        extra("陕西秦腔频道", "sx-qinqiang", "陕西", "5");
        extra("陕西体育休闲频道", "sx-sports", "陕西", "7");
        extra("农林卫视", "sx-nonglin", "陕西", "nl");
        extra("陕西移动电视", "sx-mobile", "陕西", "11");
        extra("香港卫视", "hkstv", "香港", null);
        // 凤凰卫视官方（凤凰秀游客 hd=480p HTTP-FLV，播放时现取签名，不缓存签名地址）
        extra("凤凰中文", "ph-chinese", "香港", "ph:f7f48462-9b13-485b-8101-7b54716411ec");
        extra("凤凰资讯", "ph-info", "香港", "ph:7c96b084-60e1-40a9-89c5-682b994fb680");
    }
    private static volatile Map<String, String> sxCatalog;
    private static volatile long sxCatalogAt;
    private static volatile String hkEntry;
    private static volatile long hkEntryAt;

    // ---------- 状态 ----------

    private static class ManifestEntry {
        String text;
        String url;
        long at;
        double covered;
    }

    private static class CastTicket {
        String url;
        Map<String, String> headers;
        long at;
    }

    private static class AnonEntry {
        List<String> urls;
        long expiresAt;
    }

    private static class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile String result;
        volatile String error;
    }

    private static class RegistryEntry {
        String url;
        String ref;
        Map<String, String> headers;
        boolean ignoreQuery;
        long expiresAt;
    }

    private static final ConcurrentHashMap<String, ManifestEntry> MANIFESTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CastTicket> CAST_TICKETS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Map<String, String>> CAST_HEADERS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AnonEntry> ANON_ENTRIES = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> COOLDOWN = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> LAST_HOST = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, YspManifest> PROCESSORS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Semaphore> REF_LOCKS = new ConcurrentHashMap<>();
    private static final LinkedHashMap<String, RegistryEntry> REGISTRY = new LinkedHashMap<>();

    private static final long CAST_REUSE_MS = 1_750L;
    private static final long ANON_REUSE_MS = 5_000L;
    private static final long WARMUP_REUSE_MS = 3_000L;
    private static final long COOLDOWN_MS = 30_000L;
    private static final long STALE_MAX_MS = 30_000L;
    private static final long CAST_TICKET_TTL_MS = 60_000L;
    private static final long CAST_TICKET_STALE_MS = 600_000L;
    private static final long ANON_ENTRY_CACHE_MS = 300_000L;
    private static final long RESOLVE_BUDGET_MS = 15_000L;

    private static long budgetWindowStart;
    private static int budgetCount;

    // ---------- 入口 ----------

    public static Object[] proxy(Map<String, String> params) {
        String type = params.get("type");
        try {
            if (type == null || type.isEmpty()) return channelList();
            if ("manifest".equals(type)) return manifest(params.get("ref"));
            if ("flv".equals(type)) return phoenixStream(params.get("ref"));
            if ("seg".equals(type)) return segment(params);
            return error(400, "unknown type");
        } catch (Throwable e) {
            SpiderDebug.log("[YSP] proxy failed type=" + type + " err=" + e.getClass().getName() + ": " + e.getMessage()
                    + (e.getCause() != null ? " cause=" + e.getCause().getClass().getName() + ": " + e.getCause().getMessage() : ""));
            return error(500, "ysp failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static Object[] channelList() {
        StringBuilder sb = new StringBuilder();
        String group = null;
        for (Def def : DEFS) {
            String g = def.name.contains("卫视") || def.slug.equals("cetv1") || def.slug.equals("gxpd") ? "央卫视" : "央视";
            if (!g.equals(group)) { group = g; sb.append(group).append(",#genre#\n"); }
            sb.append(def.name).append(",")
                    .append(Proxy.getUrl()).append("?do=ysp&type=manifest&ref=").append(def.slug)
                    .append("\n");
        }
        for (Extra e : EXTRAS) {
            if (!e.group.equals(group)) { group = e.group; sb.append(group).append(",#genre#\n"); }
            sb.append(e.name).append(",")
                    .append(Proxy.getUrl()).append("?do=ysp&type=")
                    .append(e.key != null && e.key.startsWith("ph:") ? "flv" : "manifest")
                    .append("&ref=").append(e.slug)
                    .append("\n");
        }
        SpiderDebug.log("[YSP] channels=" + (DEFS.size() + EXTRAS.size()) + " groups=央视/央卫视/陕西/香港");
        return new Object[]{200, "text/plain; charset=utf-8",
                new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.UTF_8))};
    }

    private static Object[] manifest(String slug) {
        Extra extra = slug == null ? null : EXTRA_BY_SLUG.get(slug);
        if (extra != null) {
            long start = System.currentTimeMillis();
            String text = extraManifest(extra);
            if (text == null) return error(404, "unavailable");
            SpiderDebug.log("[YSP] manifest ref=" + extra.slug + " cost=" + (System.currentTimeMillis() - start) + "ms");
            return new Object[]{200, "application/vnd.apple.mpegurl; charset=utf-8",
                    new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))};
        }
        Def def = slug == null ? null : BY_SLUG.get(slug);
        if (def == null) return error(404, "unknown channel");
        long start = System.currentTimeMillis();
        String text = resolveMerged(def);
        if (text == null) return error(404, "unavailable");
        SpiderDebug.log("[YSP] manifest ref=" + def.ref() + " cost=" + (System.currentTimeMillis() - start) + "ms");
        return new Object[]{200, "application/vnd.apple.mpegurl; charset=utf-8",
                new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))};
    }

    private static Object[] segment(Map<String, String> params) {
        String key = params.get("key");
        RegistryEntry entry = registryLookup(key);
        if (entry == null) return error(404, "key expired");
        Map<String, String> headers = new HashMap<>();
        if (entry.headers != null) headers.putAll(entry.headers);
        String range = params.get("range");
        if (range == null) range = params.get("Range");
        if (range != null && !range.isEmpty()) headers.put("Range", range);
        YspHttp.Result result;
        try {
            result = YspHttp.get(entry.url, headers, 20_000L);
        } catch (Exception e) {
            return error(502, "upstream failed");
        }
        if (result.code == 403 && entry.ignoreQuery) {
            YspHttp.Result resigned = resign(entry, headers);
            if (resigned != null) result = resigned;
        }
        String ext = params.get("ext");
        Map<String, String> respHeaders = new HashMap<>();
        respHeaders.put("Accept-Ranges", "bytes");
        respHeaders.put("Cache-Control", "no-store");
        String contentRange = result.headers.get("content-range");
        if (contentRange != null) respHeaders.put("Content-Range", contentRange);
        return new Object[]{result.code, contentType(ext), new ByteArrayInputStream(result.body), respHeaders};
    }

    private static YspHttp.Result resign(RegistryEntry entry, Map<String, String> headers) {
        String name = YspManifest.fileName(entry.url);
        Matcher matcher = Pattern.compile("[-_](\\d+)\\.[A-Za-z0-9]+$").matcher(name);
        if (!matcher.find()) return null;
        String seq = matcher.group(1);
        Def def = BY_SLUG.get(entry.ref.replace("ysp-", ""));
        if (def == null || def.liveId == null) return null;
        String current = entry.url;
        String lastFresh = null;
        for (int round = 0; round < 2; round++) {
            String fresh = freshCastSegmentUrl(def, seq);
            if (fresh == null) return null;
            if (fresh.equals(current) && round == 1) return null;
            if (fresh.equals(lastFresh)) return null;
            lastFresh = fresh;
            if (fresh.equals(current)) continue;
            try {
                YspHttp.Result result = YspHttp.get(fresh, headers, 20_000L);
                SpiderDebug.log("[YSP] seg 403 resign ref=" + entry.ref + " round=" + round + " code=" + result.code);
                if (result.code >= 200 && result.code < 300) return result;
                if (result.code != 403) return result;
                current = fresh;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    // ---------- resolve（合并 + 复用 + 冷却） ----------

    private static String resolveMerged(Def def) {
        Pending mine = new Pending();
        Pending existing = PENDING.putIfAbsent(def.ref(), mine);
        if (existing != null) {
            try {
                existing.latch.await(RESOLVE_BUDGET_MS + 5_000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return existing.result;
        }
        try {
            mine.result = resolve(def);
            return mine.result;
        } catch (Exception e) {
            mine.error = e.getMessage();
            return staleText(def);
        } finally {
            PENDING.remove(def.ref(), mine);
            mine.latch.countDown();
        }
    }

    private static String resolve(Def def) {
        long now = System.currentTimeMillis();
        String reusable = reusableOrCooldown(def, now);
        if (reusable != null) return reusable;
        if (def.liveId != null) {
            Semaphore lock = refLock(def.ref());
            lock.acquireUninterruptibly();
            try {
                reusable = reusableOrCooldown(def, System.currentTimeMillis());
                if (reusable != null) return reusable;
                return resolveUpstream(def);
            } finally {
                lock.release();
            }
        }
        return resolveUpstream(def);
    }

    private static String reusableOrCooldown(Def def, long now) {
        ManifestEntry entry = MANIFESTS.get(def.ref());
        if (entry != null) {
            long age = now - entry.at;
            long reuse = def.liveId != null ? CAST_REUSE_MS
                    : (entry.covered > 0 && entry.covered < 12 ? WARMUP_REUSE_MS : ANON_REUSE_MS);
            if (age < reuse) return entry.text;
        }
        Long cooldownUntil = COOLDOWN.get(def.ref());
        if (cooldownUntil != null && now < cooldownUntil) {
            if (entry != null && now - entry.at <= STALE_MAX_MS) return entry.text;
            return null;
        }
        return null;
    }

    private static String staleText(Def def) {
        ManifestEntry entry = MANIFESTS.get(def.ref());
        if (entry != null && System.currentTimeMillis() - entry.at <= STALE_MAX_MS) return entry.text;
        return null;
    }

    private static String resolveUpstream(Def def) {
        long deadline = System.currentTimeMillis() + RESOLVE_BUDGET_MS;
        boolean retriedAnon = false;
        boolean retriedCast = false;
        while (true) {
            UrlList urls;
            boolean fromAnonCache = false;
            try {
                urls = entryUrls(def, deadline);
                fromAnonCache = urls != null && urls.fromCache;
            } catch (NeedLogin e) {
                SpiderDebug.log("[YSP] need login ref=" + def.ref());
                return null;
            } catch (Exception e) {
                SpiderDebug.log("[YSP] entry failed ref=" + def.ref() + " err=" + e.getMessage());
                return staleText(def);
            }
            if (urls == null || urls.isEmpty()) return staleText(def);

            ManifestFetch fetch = fetchManifests(def, urls, deadline);
            if (fetch.text != null) {
                return processAndStore(def, fetch);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (fromAnonCache && !retriedAnon && remaining > 2_500) {
                retriedAnon = true;
                ANON_ENTRIES.remove(def.ref());
                continue;
            }
            if (fetch.all403) {
                if (def.liveId != null && CAST_HEADERS.containsKey(def.ref()) && !retriedCast && remaining > 2_500) {
                    retriedCast = true;
                    CAST_TICKETS.remove(def.ref());
                    CAST_HEADERS.remove(def.ref());
                    SpiderDebug.log("[YSP] manifest all403 cast reticket ref=" + def.ref());
                    continue;
                }
                if (def.liveId == null || !CAST_HEADERS.containsKey(def.ref())) {
                    COOLDOWN.put(def.ref(), System.currentTimeMillis() + COOLDOWN_MS);
                }
            }
            return staleText(def);
        }
    }

    private static class UrlList extends ArrayList<String> {
        boolean fromCache;
    }

    private static class NeedLogin extends Exception {
    }

    private static UrlList entryUrls(Def def, long deadline) throws Exception {
        if (def.liveId != null) {
            CastTicket ticket = CAST_TICKETS.get(def.ref());
            long now = System.currentTimeMillis();
            if (ticket != null && now - ticket.at < CAST_TICKET_TTL_MS) {
                CAST_HEADERS.put(def.ref(), ticket.headers);
                UrlList urls = new UrlList();
                urls.add(ticket.url);
                return urls;
            }
            YspCast.GATE.acquireUninterruptibly();
            YspCast.StreamResult stream;
            try {
                stream = YspCast.castUrls(def.liveId);
            } finally {
                YspCast.GATE.release();
            }
            if (stream != null) {
                CastTicket fresh = new CastTicket();
                fresh.url = stream.url;
                fresh.headers = stream.headers;
                fresh.at = System.currentTimeMillis();
                CAST_TICKETS.put(def.ref(), fresh);
                CAST_HEADERS.put(def.ref(), stream.headers);
                UrlList urls = new UrlList();
                urls.add(stream.url);
                return urls;
            }
            if (ticket != null && now - ticket.at < CAST_TICKET_STALE_MS) {
                CAST_HEADERS.put(def.ref(), ticket.headers);
                UrlList urls = new UrlList();
                urls.add(ticket.url);
                return urls;
            }
            CAST_HEADERS.remove(def.ref());
            SpiderDebug.log("[YSP] cast fallback anon ref=" + def.ref());
        }
        return anonEntryUrls(def, deadline);
    }

    private static UrlList anonEntryUrls(Def def, long deadline) throws Exception {
        AnonEntry cached = ANON_ENTRIES.get(def.ref());
        if (cached != null && System.currentTimeMillis() < cached.expiresAt) {
            UrlList urls = new UrlList();
            urls.addAll(cached.urls);
            urls.fromCache = true;
            return urls;
        }
        if (!MANIFESTS.containsKey(def.ref())) acquireTicketBudget();
        YspCKey.Ticket ticket = YspCKey.create(def.channelId);
        String query = buildQuery(def, ticket);
        long timeout = Math.min(12_000L, Math.max(2_000L, deadline - System.currentTimeMillis()));
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "qqlive");
        headers.put("Accept", "application/json");
        YspHttp.Result resp = YspHttp.get("https://bkliveinfo.ysp.cctv.cn/?" + query, headers, timeout);
        if (resp.code < 200 || resp.code >= 300) throw new Exception("anon entry http " + resp.code);
        JSONObject json = new JSONObject(resp.text());
        int iretcode = json.optInt("iretcode", -1);
        if (iretcode == 25) throw new NeedLogin();
        if (iretcode != 0) {
            String err = json.optString("errinfo", "");
            throw new Exception(err.isEmpty() ? "iretcode=" + iretcode : err);
        }
        List<String> urls = collectUrls(json);
        urls = orderByPreferredHost(def, urls);
        if (urls.isEmpty()) throw new Exception("no hls urls");
        UrlList result = new UrlList();
        result.addAll(urls);
        return result;
    }

    private static String buildQuery(Def def, YspCKey.Ticket ticket) throws Exception {
        LinkedHashMap<String, String> params = new LinkedHashMap<>();
        params.put("atime", "120");
        params.put("livepid", def.livePid);
        params.put("cnlid", def.channelId);
        params.put("appVer", "V8.22.1035.3031");
        params.put("app_version", "300090");
        params.put("caplv", "1");
        params.put("cmd", "2");
        params.put("defn", def.defn);
        params.put("device", "iPhone");
        params.put("encryptVer", "4.2");
        params.put("getpreviewinfo", "0");
        params.put("hevclv", "0");
        params.put("lang", "zh-Hans_CN");
        params.put("livequeue", "0");
        params.put("logintype", "1");
        params.put("nettype", "1");
        params.put("newnettype", "1");
        params.put("newplatform", "4330403");
        params.put("platform", "4330403");
        params.put("sdtfrom", "v3021");
        params.put("spacode", "23");
        params.put("spaudio", "1");
        params.put("spdemuxer", "6");
        params.put("spdrm", "2");
        params.put("spdynamicrange", "1");
        params.put("spflv", "1");
        params.put("spflvaudio", "1");
        params.put("sphdrfps", "60");
        params.put("sphttps", "1");
        params.put("spvcode", "SCgzMDoxMDgwLDYwOjEwODB8MzA6MTA4MCw2MDoxMDgwKQ==");
        params.put("spvideo", "4");
        params.put("stream", "1");
        params.put("system", "1");
        params.put("sysver", "ios18.2.1");
        params.put("uhd_flag", "0");
        params.put("cKey", ticket.cKey);
        params.put("guid", ticket.guid);
        params.put("fntick", String.valueOf(ticket.timestamp));
        params.put("flowid", ticket.flowId);
        params.put("playbacktime", "0");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (sb.length() > 0) sb.append("&");
            sb.append(entry.getKey()).append("=").append(URLEncoder.encode(entry.getValue(), "UTF-8"));
        }
        return sb.toString();
    }

    private static List<String> collectUrls(JSONObject json) {
        List<String> backups = new ArrayList<>();
        Object back = json.opt("backurl_list");
        if (back == null) back = json.opt("backurlList");
        if (back == null) back = json.opt("backurl");
        if (back instanceof JSONArray) {
            JSONArray array = (JSONArray) back;
            for (int i = 0; i < array.length(); i++) {
                Object item = array.opt(i);
                if (item instanceof String) backups.add((String) item);
                else if (item instanceof JSONObject) {
                    String url = ((JSONObject) item).optString("url", "");
                    if (url.isEmpty()) url = ((JSONObject) item).optString("playurl", "");
                    if (!url.isEmpty()) backups.add(url);
                }
            }
        } else if (back instanceof String) {
            for (String part : ((String) back).split("[;,]")) {
                if (!part.trim().isEmpty()) backups.add(part.trim());
            }
        }
        List<String> ordered = new ArrayList<>(backups);
        String main = json.optString("playurl", "");
        if (!main.isEmpty()) ordered.add(main);
        List<String> result = new ArrayList<>();
        for (String url : ordered) {
            if (isOfficialMediaUrl(url) && !result.contains(url)) result.add(url);
        }
        return result;
    }

    private static boolean isOfficialMediaUrl(String value) {
        try {
            URI uri = new URI(value);
            if (!"https".equals(uri.getScheme())) return false;
            String host = uri.getHost();
            if (host == null) return false;
            return host.equals("cctv.cn") || host.endsWith(".cctv.cn")
                    || host.equals("cctv.com") || host.endsWith(".cctv.com");
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> orderByPreferredHost(Def def, List<String> urls) {
        String preferred = LAST_HOST.get(def.ref());
        if (preferred == null) return urls;
        List<String> sorted = new ArrayList<>(urls);
        Collections.sort(sorted, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                boolean aPref = preferred.equals(YspHttp.hostOf(a));
                boolean bPref = preferred.equals(YspHttp.hostOf(b));
                return Boolean.compare(bPref, aPref);
            }
        });
        return sorted;
    }

    private static synchronized void acquireTicketBudget() throws Exception {
        long now = System.currentTimeMillis();
        if (now - budgetWindowStart >= 60_000L) {
            budgetWindowStart = now;
            budgetCount = 0;
        }
        if (++budgetCount > 20) throw new Exception("ticket budget exceeded");
    }

    // ---------- 清单获取与处理 ----------

    private static class ManifestFetch {
        String text;
        String url;
        boolean all403 = true;
    }

    private static ManifestFetch fetchManifests(Def def, List<String> urls, long deadline) {
        ManifestFetch fetch = new ManifestFetch();
        Map<String, String> headers = upstreamHeaders(def);
        for (String url : urls) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 500) break;
            try {
                String[] result = fetchManifest(url, headers, Math.min(3_000L, remaining));
                if (result != null) {
                    fetch.text = result[0];
                    fetch.url = result[1];
                    fetch.all403 = false;
                    LAST_HOST.put(def.ref(), YspHttp.hostOf(result[1]));
                    COOLDOWN.remove(def.ref());
                    if (!CAST_HEADERS.containsKey(def.ref())) {
                        AnonEntry entry = ANON_ENTRIES.get(def.ref());
                        List<String> ordered = new ArrayList<>();
                        ordered.add(url);
                        for (String u : urls) if (!u.equals(url)) ordered.add(u);
                        AnonEntry fresh = new AnonEntry();
                        fresh.urls = ordered;
                        fresh.expiresAt = entry != null && entry.expiresAt > System.currentTimeMillis()
                                ? entry.expiresAt : System.currentTimeMillis() + ANON_ENTRY_CACHE_MS;
                        ANON_ENTRIES.put(def.ref(), fresh);
                    }
                    return fetch;
                }
            } catch (ManifestHttpException e) {
                if (e.code != 403) fetch.all403 = false;
            } catch (Exception e) {
                fetch.all403 = false;
            }
        }
        return fetch;
    }

    private static class ManifestHttpException extends Exception {
        final int code;

        ManifestHttpException(int code) {
            this.code = code;
        }
    }

    /** 返回 {正文, 最终URL}，失败抛异常。 */
    private static String[] fetchManifest(String url, Map<String, String> headers, long timeoutMs) throws Exception {
        YspHttp.Result resp = YspHttp.get(url, headers, timeoutMs);
        if (resp.code < 200 || resp.code >= 300) throw new ManifestHttpException(resp.code);
        String text = resp.text();
        if (!text.trim().startsWith("#EXTM3U")) throw new Exception("not m3u8");
        String variant = firstVariant(text, resp.finalUrl);
        if (variant != null && isOfficialMediaUrl(variant)) {
            YspHttp.Result sub = YspHttp.get(variant, headers, timeoutMs);
            if (sub.code >= 200 && sub.code < 300 && sub.text().trim().startsWith("#EXTM3U")) {
                text = sub.text();
                resp = sub;
            }
        }
        boolean hasSegment = false;
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                hasSegment = true;
                break;
            }
        }
        if (!hasSegment) throw new Exception("empty manifest");
        return new String[]{text, resp.finalUrl};
    }

    private static String firstVariant(String text, String base) {
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().startsWith("#EXT-X-STREAM-INF")) {
                for (int j = i + 1; j < lines.length; j++) {
                    String line = lines[j].trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    return YspManifest.resolve(base, line);
                }
            }
        }
        return null;
    }

    private static Map<String, String> upstreamHeaders(Def def) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept", "application/vnd.apple.mpegurl,application/json,*/*");
        headers.put("Referer", "https://live.cctv.cn/");
        headers.put("User-Agent", "qqlive");
        Map<String, String> cast = CAST_HEADERS.get(def.ref());
        if (cast != null) headers.putAll(cast);
        return headers;
    }

    private static String processAndStore(Def def, ManifestFetch fetch) {
        long now = System.currentTimeMillis();
        boolean cast = CAST_HEADERS.containsKey(def.ref());
        String processed;
        double covered = 0;
        if (cast) {
            processed = injectCastStartOffset(tailCastSegments(fetch.text));
        } else {
            YspManifest processor = PROCESSORS.get(def.ref());
            if (processor == null) {
                processor = new YspManifest();
                YspManifest prev = PROCESSORS.putIfAbsent(def.ref(), processor);
                if (prev != null) processor = prev;
            }
            processed = processor.process(fetch.text, fetch.url, now);
            covered = processor.coveredSeconds;
        }
        String rewritten = rewriteToProxy(def, processed, fetch.url, cast);
        ManifestEntry entry = new ManifestEntry();
        entry.text = rewritten;
        entry.url = fetch.url;
        entry.at = now;
        entry.covered = covered;
        MANIFESTS.put(def.ref(), entry);
        return rewritten;
    }

    private static String tailCastSegments(String text) {
        String[] lines = text.replace("\r", "").split("\n", -1);
        List<Integer> urlIndexes = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.isEmpty() && !line.startsWith("#")) urlIndexes.add(i);
        }
        if (urlIndexes.size() <= 6) return text;
        int firstUrl = urlIndexes.get(0);
        int keepFrom = urlIndexes.get(urlIndexes.size() - 6);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < firstUrl; i++) out.append(lines[i]).append("\n");
        for (int i = keepFrom - 1; i < lines.length; i++) {
            if (i < keepFrom - 1) continue;
            String line = lines[i];
            if (i == keepFrom - 1 && !line.trim().startsWith("#EXTINF")) continue;
            if (line.trim().startsWith("#EXT-X-ENDLIST")) continue;
            out.append(line);
            if (i < lines.length - 1) out.append("\n");
        }
        return out.toString();
    }

    private static String injectCastStartOffset(String text) {
        String[] lines = text.replace("\r", "").split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean injected = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().startsWith("#EXT-X-START:")) continue;
            if (!injected && (line.trim().startsWith("#EXTINF") || (!line.trim().isEmpty() && !line.trim().startsWith("#")))) {
                out.append("#EXT-X-START:TIME-OFFSET=-12,PRECISE=NO\n");
                injected = true;
            }
            out.append(line);
            if (i < lines.length - 1) out.append("\n");
        }
        if (!injected) out.append("#EXT-X-START:TIME-OFFSET=-12,PRECISE=NO\n");
        return out.toString();
    }

    // ---------- 代理改写与注册表 ----------

    private static String rewriteToProxy(Def def, String text, String baseUrl, boolean cast) {
        String[] lines = text.replace("\uFEFF", "").replace("\r", "").split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean nextIsVariant = false;
        Pattern uriPattern = Pattern.compile("URI=\"([^\"]+)\"");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("#")) {
                Matcher matcher = uriPattern.matcher(line);
                StringBuffer replaced = new StringBuffer();
                while (matcher.find()) {
                    String absolute = YspManifest.resolve(baseUrl, matcher.group(1));
                    String fallback = (trimmed.startsWith("#EXT-X-MEDIA")
                            || trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF")
                            || trimmed.startsWith("#EXT-X-IMAGE-STREAM-INF")) ? "m3u8" : "key";
                    matcher.appendReplacement(replaced,
                            Matcher.quoteReplacement("URI=\"" + proxyUrl(def, absolute, cast, fallback) + "\""));
                }
                matcher.appendTail(replaced);
                out.append(replaced);
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) nextIsVariant = true;
            } else if (!trimmed.isEmpty()) {
                String absolute = YspManifest.resolve(baseUrl, trimmed);
                out.append(proxyUrl(def, absolute, cast, nextIsVariant ? "m3u8" : "ts"));
                nextIsVariant = false;
            } else {
                out.append(line);
            }
            if (i < lines.length - 1) out.append("\n");
        }
        return out.toString();
    }

    private static String rewriteExtra(String ref, String text, String baseUrl, Map<String, String> headers) {
        String[] lines = text.replace("\uFEFF", "").replace("\r", "").split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean nextIsVariant = false;
        Pattern uriPattern = Pattern.compile("URI=\"([^\"]+)\"");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("#")) {
                Matcher matcher = uriPattern.matcher(line);
                StringBuffer replaced = new StringBuffer();
                while (matcher.find()) {
                    String absolute = YspManifest.resolve(baseUrl, matcher.group(1));
                    matcher.appendReplacement(replaced, Matcher.quoteReplacement(
                            "URI=\"" + proxyUrlRef(ref, absolute, headers, "key") + "\""));
                }
                matcher.appendTail(replaced);
                out.append(replaced);
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) nextIsVariant = true;
            } else if (!trimmed.isEmpty()) {
                String absolute = YspManifest.resolve(baseUrl, trimmed);
                out.append(proxyUrlRef(ref, absolute, headers, nextIsVariant ? "m3u8" : "ts"));
                nextIsVariant = false;
            } else {
                out.append(line);
            }
            if (i < lines.length - 1) out.append("\n");
        }
        return out.toString();
    }

    private static String proxyUrlRef(String ref, String absolute, Map<String, String> headers, String fallbackExt) {
        if (!absolute.startsWith("http://") && !absolute.startsWith("https://")) return absolute;
        String key = "s" + md5(ref + "|" + absolute).substring(0, 16);
        RegistryEntry entry = new RegistryEntry();
        entry.url = absolute;
        entry.ref = ref;
        entry.headers = headers;
        entry.ignoreQuery = false;
        entry.expiresAt = System.currentTimeMillis() + 600_000L;
        synchronized (REGISTRY) {
            REGISTRY.remove(key);
            REGISTRY.put(key, entry);
        }
        return Proxy.getUrl() + "?do=ysp&type=seg&key=" + key + "&ext=" + extensionOf(absolute, fallbackExt);
    }

    // ---------- 陕西广电官网目录 ----------
    private static Map<String, String> sxCatalog(boolean force) throws Exception {
        long now = System.currentTimeMillis();
        Map<String, String> hit = sxCatalog;
        if (hit != null && !force && now - sxCatalogAt < 300_000L) return hit;
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36");
        headers.put("Referer", "http://live.snrtv.com/");
        YspHttp.Result r = YspHttp.get("https://toutiao.cnwest.com/static/v1/group/stream.js", headers, 15_000L);
        if (r.code < 200 || r.code >= 300) throw new Exception("sx catalog http " + r.code);
        String script = r.text();
        Matcher tv = Pattern.compile("\\bvar\\s+sTV\\s*=\\s*\"([A-Za-z0-9+/=]+)\"").matcher(script);
        Matcher radio = Pattern.compile("\\bvar\\s+sRadio\\s*=\\s*\"([A-Za-z0-9+/=]+)\"").matcher(script);
        if (!tv.find() || !radio.find() || tv.group(1).length() < 32 || radio.group(1).length() < 16)
            throw new Exception("sx catalog format");
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(tv.group(1).substring(0, 16).getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(radio.group(1).substring(0, 16).getBytes(StandardCharsets.UTF_8)));
        String plain = new String(cipher.doFinal(Base64.decode(tv.group(1).substring(16), Base64.DEFAULT)), StandardCharsets.UTF_8)
                .replaceAll("\\u0000+$", "");
        JSONObject group = new JSONObject(plain).optJSONObject("sxbc");
        if (group == null) throw new Exception("sx catalog no group");
        Map<String, String> urls = new HashMap<>();
        for (Extra e : EXTRAS) {
            if (e.key == null || e.key.startsWith("ph:")) continue;
            JSONObject ch = group.optJSONObject(e.key);
            String url = ch == null ? null : ch.optString("m3u8", null);
            if (url != null && url.contains("stream.snrtv.com") && url.contains(".m3u8")) urls.put(e.key, url);
        }
        if (urls.isEmpty()) throw new Exception("sx catalog empty");
        sxCatalog = urls; sxCatalogAt = now;
        return urls;
    }

    // ---------- 香港卫视官网入口 ----------
    private static String hkEntry() throws Exception {
        long now = System.currentTimeMillis();
        if (hkEntry != null && now - hkEntryAt < 600_000L) return hkEntry;
        Map<String, String> headers = hkHeaders();
        headers.put("Accept", "application/json, text/plain, */*");
        YspHttp.Result r = YspHttp.get("https://hkstv.tv/services/live/default", headers, 15_000L);
        if (r.code < 200 || r.code >= 300) throw new Exception("hk channel http " + r.code);
        JSONObject data = new JSONObject(r.text()).optJSONObject("data");
        String sourceId = data == null ? "" : data.optString("sourceid", "");
        if (!sourceId.matches("[A-Za-z0-9_-]{1,64}")) throw new Exception("hk sourceid");
        YspHttp.Result p = YspHttp.get("https://hkstv.tv/lives/api/player/" + URLEncoder.encode(sourceId, "UTF-8")
                + "?mode=live&protocal=hls", headers, 15_000L);
        if (p.code < 200 || p.code >= 300) throw new Exception("hk player http " + p.code);
        JSONObject pj = new JSONObject(p.text());
        String url = pj.optString("url", "");
        if (url.isEmpty() && pj.optJSONObject("data") != null) url = pj.optJSONObject("data").optString("url", "");
        url = url.replaceFirst("^http:", "https:");
        if (!url.startsWith("https://webcast.hkstv.tv/livestream/" + sourceId + "/playlist.m3u8"))
            throw new Exception("hk entry url");
        hkEntry = url; hkEntryAt = now;
        return url;
    }

    private static Map<String, String> hkHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        headers.put("Referer", "https://hkstv.tv/");
        return headers;
    }

    private static String extraManifest(Extra e) {
        try {
            if (e.key != null && e.key.startsWith("ph:")) return null;
            if (e.key != null) {
                String url = sxCatalog(false).get(e.key);
                if (url == null) return null;
                for (int attempt = 0; attempt < 3; attempt++) {
                    String req = stripQuery(url) + "?_=" + (System.currentTimeMillis() / 1000) + (attempt > 0 ? "-" + attempt : "");
                    YspHttp.Result r = YspHttp.get(req, null, attempt < 2 ? 3_000L : 15_000L);
                    if (r.code >= 200 && r.code < 300 && r.text().trim().startsWith("#EXTM3U"))
                        return rewriteExtra(e.slug, r.text(), req, null);
                    if (r.code == 404) {
                        String fresh = sxCatalog(true).get(e.key);
                        if (fresh != null && !fresh.equals(url)) { url = fresh; continue; }
                    }
                }
                return null;
            }
            String entry = hkEntry();
            Map<String, String> headers = hkHeaders();
            YspHttp.Result master = YspHttp.get(entry, headers, 15_000L);
            if (master.code < 200 || master.code >= 300 || !master.text().trim().startsWith("#EXTM3U")) return null;
            String variant = null;
            String[] lines = master.text().replace("\r", "").split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].trim().startsWith("#EXT-X-STREAM-INF")) continue;
                for (int j = i + 1; j < lines.length; j++) {
                    String v = lines[j].trim();
                    if (!v.isEmpty() && !v.startsWith("#")) { variant = YspManifest.resolve(entry, v); break; }
                }
                if (variant != null) break;
            }
            if (variant == null) return rewriteExtra(e.slug, master.text(), entry, headers);
            if (!variant.startsWith("https://webcast.hkstv.tv/livestream/")) return null;
            YspHttp.Result media = YspHttp.get(variant, headers, 15_000L);
            if (media.code < 200 || media.code >= 300 || !media.text().contains("#EXTINF:")) return null;
            return rewriteExtra(e.slug, media.text(), variant, headers);
        } catch (Exception ex) {
            SpiderDebug.log("[YSP] extra failed ref=" + e.slug + " err=" + ex.getMessage());
            return null;
        }
    }

    // ---------- 凤凰卫视官方（凤凰秀游客 480p FLV） ----------
    private static Map<String, String> phHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        headers.put("Referer", "https://www.fengshows.com/live");
        headers.put("Accept", "application/json");
        headers.put("fengshows-client", "app(fs-web,1000000);");
        return headers;
    }

    // 凤凰秀游客接口对取票频率敏感：突发流每 1~2 秒重连时若每次都取新票，
    // 约 30~60 次/分钟会触发 IP 限流（api 全 403）。对策：签名票按 txTime
    // 有效期（约 30 秒）缓存复用、api 全局节流、403 冷却退避不连打。
    private static final Object PH_API_LOCK = new Object();
    private static long phLastApiAt;
    private static long phCooldownUntil;
    private static long phCooldownMs = 60_000L;
    private static long phNetCooldownMs = 10_000L;
    private static long phLastTicketFetchAt;
    private static final long PH_TICKET_MIN_INTERVAL_MS = 10_000L;
    private static final Map<String, Object[]> PH_TICKET = new HashMap<>(); // liveId -> {url, expiryMs}
    // liveId -> {连续 stream 403/网络失败次数, 冷却截止时刻, 下次冷却时长}
    private static final Map<String, long[]> PH_STREAM_STATE = new HashMap<>();
    private static final Map<String, Object[]> PH_DETAIL = new HashMap<>(); // liveId -> {available, atMs}

    private static class PhoenixCooldown extends Exception {
        final long waitMs;
        PhoenixCooldown(long waitMs) { super("phoenix api cooldown " + (waitMs / 1000) + "s"); this.waitMs = waitMs; }
    }

    private static JSONObject phApi(String path) throws Exception {
        synchronized (PH_API_LOCK) {
            long now = System.currentTimeMillis();
            if (now < phCooldownUntil) throw new PhoenixCooldown(phCooldownUntil - now);
            long pace = phLastApiAt + 1_500L - now;
            if (pace > 0) {
                try { Thread.sleep(pace); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            phLastApiAt = System.currentTimeMillis();
            YspHttp.Result r;
            try {
                r = YspHttp.get("https://api.fengshows.cn/" + path, phHeaders(), 15_000L);
            } catch (Exception e) {
                // DNS/网络失败同样退避冷却：旧版每约 4 秒重试一次解析，
                // 既打不通也刷日志；冷却 10 秒起翻倍、上限 60 秒，
                // 期间中继暂停重连（PhoenixCooldown），不连打 api。
                phCooldownUntil = System.currentTimeMillis() + phNetCooldownMs;
                SpiderDebug.log("[YSP] phoenix api net fail err=" + e.getMessage()
                        + " cooldown=" + (phNetCooldownMs / 1000) + "s");
                phNetCooldownMs = Math.min(phNetCooldownMs * 2, 60_000L);
                throw new PhoenixCooldown(phCooldownUntil - System.currentTimeMillis());
            }
            if (r.code == 403 || r.code == 429) {
                phCooldownUntil = System.currentTimeMillis() + phCooldownMs;
                SpiderDebug.log("[YSP] phoenix api http " + r.code + " cooldown=" + (phCooldownMs / 1000) + "s");
                phCooldownMs = Math.min(phCooldownMs * 2, 300_000L);
                throw new PhoenixCooldown(phCooldownUntil - System.currentTimeMillis());
            }
            if (r.code < 200 || r.code >= 300) throw new Exception("phoenix api http " + r.code);
            phCooldownMs = 60_000L;
            phNetCooldownMs = 10_000L;
            JSONObject body = new JSONObject(r.text());
            if (body.has("status") && !"0".equals(String.valueOf(body.opt("status"))))
                throw new Exception("phoenix api status " + body.opt("status"));
            JSONObject data = body.optJSONObject("data");
            return data != null ? data : body;
        }
    }

    /**
     * 取签名地址：优先复用未过期票据（零 api 调用），过期才取新票。
     * 真机教训：stream 403 后立即作废票据强制取新票，会几秒一次打
     * auth-url，把 api 打到 403 乃至 DNS 解析失败。故强制刷新也受
     * 取票最小间隔 10 秒约束：间隔内有有效缓存就同票重试，没有缓存
     * 就等满间隔再取（预留时隙防多线程同时取票）。
     */
    private static String phTicket(String liveId, boolean forceFresh) throws Exception {
        long waitMs;
        synchronized (PH_TICKET) {
            long now = System.currentTimeMillis();
            Object[] cached = PH_TICKET.get(liveId);
            boolean valid = cached != null && now < (Long) cached[1];
            if (valid && (!forceFresh || now - phLastTicketFetchAt < PH_TICKET_MIN_INTERVAL_MS))
                return (String) cached[0];
            waitMs = Math.max(0L, phLastTicketFetchAt + PH_TICKET_MIN_INTERVAL_MS - now);
            phLastTicketFetchAt = now + waitMs;
        }
        if (waitMs > 0) {
            SpiderDebug.log("[YSP] phoenix ticket fetch wait=" + waitMs + "ms");
            try { Thread.sleep(waitMs); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new Exception("phoenix ticket wait interrupted");
            }
        }
        JSONObject ticket = phApi("hub/live/auth-url?live_qa=hd&live_id=" + liveId);
        String url = ticket.optString("live_url", "");
        long expiry = System.currentTimeMillis() + 20_000L;
        Matcher m = Pattern.compile("[?&]txTime=([0-9a-fA-F]+)").matcher(url);
        if (m.find()) {
            try {
                long tx = Long.parseLong(m.group(1), 16) * 1000L;
                // txTime 是签名过期时刻；提前 5 秒失效，避免临界 403
                if (tx > System.currentTimeMillis()) expiry = tx - 5_000L;
            } catch (NumberFormatException ignored) { }
        }
        synchronized (PH_TICKET) { PH_TICKET.put(liveId, new Object[]{url, expiry}); }
        SpiderDebug.log("[YSP] phoenix ticket fresh ttl=" + Math.max(0, (expiry - System.currentTimeMillis()) / 1000) + "s");
        return url;
    }

    private static void phInvalidateTicket(String liveId, String url) {
        synchronized (PH_TICKET) {
            Object[] cached = PH_TICKET.get(liveId);
            if (cached != null && url.equals(cached[0])) PH_TICKET.remove(liveId);
        }
    }

    /** 频道可用性详情缓存 10 分钟，避免每次点台/探针都打 api。 */
    private static boolean phAvailable(String liveId) throws Exception {
        synchronized (PH_DETAIL) {
            Object[] cached = PH_DETAIL.get(liveId);
            if (cached != null && System.currentTimeMillis() - (Long) cached[1] < 600_000L)
                return (Boolean) cached[0];
        }
        JSONObject detail = phApi("hub/resource/live/" + liveId + "?platform=web");
        boolean ok = detail.optInt("available", 1) != 0 && !detail.optBoolean("region_unauthorized", false)
                && "tv".equals(detail.optString("live_type", "tv"));
        synchronized (PH_DETAIL) { PH_DETAIL.put(liveId, new Object[]{ok, System.currentTimeMillis()}); }
        return ok;
    }

    // 凤凰游客 FLV 上游只给约 1~2 秒的突发流就 EOF，且取流间歇 403。
    // 代理内按 FLV 标签拼接重连，重连时剥掉 FLV 头/脚本标签/音视频序列头。
    // 注意每次重连给的是与上一突发流重叠的窗口（真机日志相同 burstBytes
    // 反复出现），不去重会把同一段媒体反复喂给播放器造成画面叠加/循环，
    // 故拼接时按标签时间戳水位去重，只转发未转发过的新标签。
    private static final Map<String, Integer> PH_GENERATION = new HashMap<>();

    private static int phNextGeneration(String slug) {
        synchronized (PH_GENERATION) {
            Integer cur = PH_GENERATION.get(slug);
            int next = cur == null ? 1 : cur + 1;
            PH_GENERATION.put(slug, next);
            return next;
        }
    }

    private static boolean phIsCurrent(String slug, int generation) {
        synchronized (PH_GENERATION) {
            Integer cur = PH_GENERATION.get(slug);
            return cur != null && cur == generation;
        }
    }

    private static long phStreamCooldownRemaining(String liveId) {
        synchronized (PH_STREAM_STATE) {
            long[] st = PH_STREAM_STATE.get(liveId);
            if (st == null) return 0L;
            return Math.max(0L, st[1] - System.currentTimeMillis());
        }
    }

    /** stream 403/网络失败进入冷却：15 秒起翻倍、上限 60 秒，期间暂停 burst 重连。 */
    private static long phEnterStreamCooldown(String slug, String liveId, String reason) {
        synchronized (PH_STREAM_STATE) {
            long[] st = PH_STREAM_STATE.get(liveId);
            if (st == null) { st = new long[]{0L, 0L, 15_000L}; PH_STREAM_STATE.put(liveId, st); }
            st[0]++;
            long cooldown = st[2];
            st[1] = System.currentTimeMillis() + cooldown;
            st[2] = Math.min(st[2] * 2, 60_000L);
            SpiderDebug.log("[YSP] phoenix stream cooldown ref=" + slug + " reason=" + reason
                    + " fails=" + st[0] + " cooldown=" + (cooldown / 1000) + "s");
            return cooldown;
        }
    }

    private static void phResetStreamState(String liveId) {
        synchronized (PH_STREAM_STATE) { PH_STREAM_STATE.remove(liveId); }
    }

    private static boolean phTicketFetchAllowed() {
        synchronized (PH_TICKET) {
            return System.currentTimeMillis() - phLastTicketFetchAt >= PH_TICKET_MIN_INTERVAL_MS;
        }
    }

    /**
     * 打开上游突发流。stream 403 不立即作废票据：先同票退避重试
     * （2 秒、4 秒），仍 403 且距上次取票满 10 秒才换新票试一次；
     * 新票也 403 或取票间隔未满就进冷却（15 秒起翻倍、上限 60 秒）
     * 暂停重连，避免几秒一次取票把 api 打到限流/DNS 失败。
     * 流端 DNS/网络异常同样进冷却退避。
     */
    private static YspHttp.StreamResult phOpenBurst(String slug, String liveId) throws Exception {
        long cooling = phStreamCooldownRemaining(liveId);
        if (cooling > 0) throw new PhoenixCooldown(cooling);
        Exception last = null;
        boolean freshTried = false;
        for (int attempt = 1; attempt <= 3; attempt++) {
            boolean wantFresh = attempt == 3;
            if (wantFresh && !phTicketFetchAllowed()) break;
            String url = phTicket(liveId, wantFresh);
            if (wantFresh) freshTried = true;
            try {
                URI uri = new URI(url);
                String host = uri.getHost() == null ? "" : uri.getHost();
                int port = uri.getPort();
                if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                        || !(host.equals("fengshows.cn") || host.endsWith(".fengshows.cn")
                        || host.equals("fengshows.com") || host.endsWith(".fengshows.com"))
                        || (port != -1 && port != 80 && port != 443 && port != 8484)
                        || uri.getPath() == null || !uri.getPath().toLowerCase().endsWith(".flv")) {
                    phInvalidateTicket(liveId, url);
                    throw new Exception("phoenix bad live_url");
                }
                // 流请求不带浏览器头，对齐 ysp 的 getStreaming(emptyMap)：
                // ysp 同源单连接持续整转非常流畅，jar 带 Chrome UA/Referer/
                // fengshows-client 时上游只回约 52KB/2 秒的块就 EOF（真机日志），
                // 疑似被当网页播放器走分块模式。api 取票仍带 phHeaders。
                YspHttp.StreamResult stream = YspHttp.openStream(url, null, 60_000L);
                SpiderDebug.log("[YSP] phoenix open ref=" + slug + " code=" + stream.code
                        + " contentLength=" + stream.headers.get("content-length")
                        + " transferEncoding=" + stream.headers.get("transfer-encoding")
                        + " contentType=" + stream.headers.get("content-type"));
                if (stream.code >= 200 && stream.code < 300) {
                    phResetStreamState(liveId);
                    return stream;
                }
                try { stream.stream.close(); } catch (Exception ignored) { }
                last = new Exception("phoenix stream http " + stream.code);
                SpiderDebug.log("[YSP] phoenix burst http " + stream.code + " ref=" + slug
                        + " attempt=" + attempt + (wantFresh ? " fresh-ticket" : " same-ticket"));
                if (stream.code != 403 && stream.code != 429) {
                    // 其它状态码不换票、不作废缓存，交生产者退避重试
                    throw last;
                }
                // 403/429：保留票据同票重试；新票也拒或间隔未满由下方进冷却
            } catch (PhoenixCooldown cd) {
                throw cd;
            } catch (Exception ex) {
                if (last == ex) throw ex;
                last = ex;
                SpiderDebug.log("[YSP] phoenix burst fail ref=" + slug + " attempt=" + attempt + " err=" + ex.getMessage());
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                if (msg.contains("Unable to resolve host") || msg.contains("UnknownHost")) {
                    throw new PhoenixCooldown(phEnterStreamCooldown(slug, liveId, "dns"));
                }
                throw ex;
            }
            if (attempt < 3) {
                long wait = attempt == 1 ? 2_000L : 4_000L;
                try { Thread.sleep(wait); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); break;
                }
            }
        }
        // 同票两次 +（间隔允许时）新票一次仍 403：进冷却暂停重连，
        // 不再连环取票。冷却后票据多半已过期，届时自然取新票。
        long cooldown = phEnterStreamCooldown(slug, liveId, freshTried ? "403-fresh" : "403-same-ticket");
        PhoenixCooldown cd = new PhoenixCooldown(cooldown);
        if (last != null) cd.initCause(last);
        throw cd;
    }

    /**
     * FLV 标签级拼接流（流水线版）。
     * 旧版拉取式中继在每次突发流正常 EOF 后固定 sleep 2 秒再重连，
     * 周期约 2.4 秒只供约 50KB（约 170kbps），跟不上播放码率而卡顿；
     * 突发流本身约 0.4 秒即可取完，空窗全是 sleep 造成的。
     * 新版：生产者线程连续取突发流（EOF 立即重连）入队，播放器从
     * 队列消费；起播只攒约 2 秒媒体快速出画，之后不匀速、边到边供，
     * 让播放器自己攒缓冲（对齐 ysp 单连接整转，v5 匀速供流让播放器
     * 侧水位≈0 而卡顿）；生产者领先超 9 秒时节流，整块重复时等
     * 800ms 再重连。
     * 取票仍走缓存票据（约 2 次/分钟），重连不打 api，不加重限流。
     * 重叠窗口去重：音/视频分别记已转发时间戳水位，只转发水位之后
     * 的标签；同水位标签用内容哈希区分重复与同刻不同帧。时间戳为
     * 32 位毫秒（纪元/编码器时钟截断），比较用串行差处理回绕；
     * 编码器时钟重置（长时间无新标签且上游时间持续推进但远落后
     * 水位）时把后续标签时间戳重基到水位之后，避免永久丢弃/倒退。
     */
    private static class PhoenixRelay extends InputStream {
        private static final int QUEUE_CAP_BYTES = 6 * 1024 * 1024;
        private static final long PREBUFFER_MEDIA_MS = 2_000L;
        private static final long PREBUFFER_MAX_WAIT_MS = 4_000L;
        private static final long PRODUCER_THROTTLE_AHEAD_MS = 9_000L;

        private final String slug;
        private final String liveId;
        private final int generation;
        private final long startAt = System.currentTimeMillis();
        private final java.util.ArrayDeque<byte[]> queue = new java.util.ArrayDeque<>();
        private long queuedBytes;
        private byte[] buf = new byte[0];
        private int pos;
        private volatile boolean closed;
        private volatile boolean producerDone;
        private boolean ended;
        private boolean prebuffered;
        private long served;
        private int reconnects;
        private String endReason = "upstream-fail";
        private volatile InputStream upstream;
        private volatile long firstQueuedTs = -1;
        private volatile long lastQueuedTs = -1;
        private volatile long lastServedTs = -1;
        private long serveBaseTs = -1; // 匀速供流基准：首个供出标签的媒体时间戳
        private long serveBaseWall = -1; // 对应的墙钟时刻
        // 去重水位：下标 0=音频(8) 1=视频(9)，值为已转发最大标签时间戳
        private final long[] watermark = {-1L, -1L};
        @SuppressWarnings("unchecked")
        private final java.util.Set<Integer>[] watermarkHashes =
                new java.util.Set[]{new java.util.HashSet<Integer>(), new java.util.HashSet<Integer>()};
        private long tsOffset; // 时钟重置后给后续标签加的时间戳偏移
        private long droppedTags;
        private long forwardedTags;
        private long lastForwardAt = System.currentTimeMillis();
        private long stallBaseTs = -1;
        private long lastLogAt = System.currentTimeMillis();
        private long lastLogServed;

        PhoenixRelay(String slug, String liveId, int generation, final InputStream first) {
            this.slug = slug;
            this.liveId = liveId;
            this.generation = generation;
            Thread producer = new Thread(new Runnable() {
                @Override public void run() { produce(first); }
            }, "phoenix-relay-" + slug);
            producer.setDaemon(true);
            producer.start();
        }

        private static boolean isSeqHeader(byte[] tag, int type, int size) {
            if (size < 2 || tag.length < 13) return false;
            int b0 = tag[11] & 0xFF, b1 = tag[12] & 0xFF;
            // AAC 序列头 AF 00；AVC 序列头低 4 位 codec=7 且 AVCPacketType=0
            return (type == 8 && b0 == 0xAF && b1 == 0)
                    || (type == 9 && (b0 & 0x0F) == 7 && b1 == 0);
        }

        private static long tagTs(byte[] tag) {
            if (tag.length < 11) return -1;
            int type = tag[0] & 0xFF;
            if (type != 8 && type != 9) return -1;
            // 序列头时间戳为 0，不代表媒体时间，不能进水位/缓冲跨度
            if (isSeqHeader(tag, type, tag.length - 15)) return -1;
            return ((tag[4] & 0xFF) << 16) | ((tag[5] & 0xFF) << 8) | (tag[6] & 0xFF)
                    | ((long) (tag[7] & 0xFF) << 24);
        }

        private static void writeTagTs(byte[] tag, long ts) {
            tag[4] = (byte) (ts >> 16);
            tag[5] = (byte) (ts >> 8);
            tag[6] = (byte) ts;
            tag[7] = (byte) (ts >> 24);
        }

        /**
         * 重叠窗口去重：只放行水位之后的新标签。
         * 返回 false 的标签直接丢弃，不入队。
         */
        private boolean acceptTag(byte[] tag, int type, int size) {
            if (type != 8 && type != 9) return true; // 脚本标签只在首突发流出现
            if (isSeqHeader(tag, type, size)) return reconnects == 0;
            int idx = type == 8 ? 0 : 1;
            long raw = tagTs(tag);
            long eff = (raw + tsOffset) & 0xFFFFFFFFL;
            long now = System.currentTimeMillis();
            if (watermark[idx] >= 0) {
                // 32 位串行差：回绕后小时间戳视为水位之后，正常重叠为负
                int delta = (int) (eff - watermark[idx]);
                if (delta < 0) {
                    if (stallBaseTs < 0) stallBaseTs = eff;
                    boolean clockReset = delta < -60_000
                            && now - lastForwardAt > 20_000L
                            && (int) (eff - stallBaseTs) > 10_000;
                    if (!clockReset) { droppedTags++; return false; }
                    // 上游时钟重置：把后续时间戳重基到水位之后连续播放，
                    // 否则新时钟永远追不上旧水位、标签会被永久丢弃
                    tsOffset += watermark[idx] + 40L - eff;
                    eff = (raw + tsOffset) & 0xFFFFFFFFL;
                    watermarkHashes[0].clear();
                    watermarkHashes[1].clear();
                    SpiderDebug.log("[YSP] phoenix ts reset ref=" + slug
                            + " type=" + type + " delta=" + delta
                            + " watermark=" + watermark[idx] + " rebased=" + eff);
                } else if (delta == 0) {
                    // 同刻可能有不同帧（音视频同刻已分开记水位），
                    // 用内容哈希只丢完全相同的重复标签
                    int hash = java.util.Arrays.hashCode(tag);
                    if (watermarkHashes[idx].contains(hash)) { droppedTags++; return false; }
                    watermarkHashes[idx].add(hash);
                    if (tsOffset != 0) writeTagTs(tag, eff);
                    forwardedTags++;
                    lastForwardAt = now;
                    stallBaseTs = -1;
                    return true;
                }
            }
            int hash = java.util.Arrays.hashCode(tag);
            watermark[idx] = eff;
            watermarkHashes[idx].clear();
            watermarkHashes[idx].add(hash);
            if (tsOffset != 0) writeTagTs(tag, eff);
            forwardedTags++;
            lastForwardAt = now;
            stallBaseTs = -1;
            return true;
        }

        /** 队列领先播放的媒体时长（毫秒）；未供流时以首个入队标签为基准。 */
        private long aheadMs() {
            long base = lastServedTs >= 0 ? lastServedTs : firstQueuedTs;
            if (lastQueuedTs < 0 || base < 0) return 0;
            return Math.max(0, (int) (lastQueuedTs - base));
        }

        /** 生产者已领先约 9 秒时暂停取新突发流，避免队列无限积压变陈旧。 */
        private void throttleProducer() {
            while (!closed && prebuffered && aheadMs() > PRODUCER_THROTTLE_AHEAD_MS) {
                try { Thread.sleep(250L); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); return;
                }
            }
        }

        /**
         * 按媒体时间戳匀速供流：标签的媒体时刻未到就不供出。
         * 否则播放器会把预缓冲瞬间抽干、追到直播边缘，之后上游
         * 突发抖动直接变成卡顿（日志 aheadMs 长期为 0）。
         * 时间戳跳变（上游缺口/时钟重置）时重基，不人为插入冻结。
         */
        private void pace(byte[] chunk) {
            long ts = tagTs(chunk);
            if (ts < 0) return;
            long now = System.currentTimeMillis();
            if (serveBaseTs < 0) { serveBaseTs = ts; serveBaseWall = now; return; }
            long mediaMs = (int) (ts - serveBaseTs);
            if (mediaMs < 0) return;
            long delay = serveBaseWall + mediaMs - now;
            if (delay > 2_500L) { // 媒体时间跳变：重基到当前时刻立即供出
                serveBaseTs = ts;
                serveBaseWall = now;
                return;
            }
            while (delay > 0 && !closed) {
                try { Thread.sleep(Math.min(delay, 100L)); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); return;
                }
                delay = serveBaseWall + mediaMs - System.currentTimeMillis();
            }
        }

        private boolean enqueue(byte[] chunk) {
            synchronized (queue) {
                while (!closed && queuedBytes > QUEUE_CAP_BYTES) {
                    try { queue.wait(1_000L); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt(); return false;
                    }
                }
                if (closed) return false;
                queue.addLast(chunk);
                queuedBytes += chunk.length;
                long ts = tagTs(chunk);
                if (ts >= 0) {
                    if (firstQueuedTs < 0) firstQueuedTs = ts;
                    if (lastQueuedTs < 0 || (int) (ts - lastQueuedTs) > 0) lastQueuedTs = ts;
                }
                queue.notifyAll();
                return true;
            }
        }

        private boolean readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
            int got = 0;
            while (got < len) {
                int n = in.read(dst, off + got, len - got);
                if (n < 0) return false;
                got += n;
            }
            return true;
        }

        private void produce(InputStream first) {
            InputStream in = first;
            boolean firstBurst = true;
            long backoffMs = 500L;
            try {
                while (!closed) {
                    if (!phIsCurrent(slug, generation)) { endReason = "superseded"; break; }
                    long burstStart = System.currentTimeMillis();
                    long burstBytes = 0;
                    long burstForwardBytes = 0;
                    long burstDropped0 = droppedTags;
                    long burstForwarded0 = forwardedTags;
                    try {
                        if (in == null) {
                            throttleProducer();
                            if (closed) break;
                            YspHttp.StreamResult next = phOpenBurst(slug, liveId);
                            in = next.stream;
                            reconnects++;
                        }
                        upstream = in;
                        byte[] header = new byte[13];
                        if (!readFully(in, header, 0, 13) || header[0] != 'F' || header[1] != 'L' || header[2] != 'V')
                            throw new IOException("phoenix burst bad header");
                        if (firstBurst) {
                            firstBurst = false;
                            if (!enqueue(header)) break;
                            burstBytes += header.length;
                        }
                        while (!closed) {
                            byte[] tagHead = new byte[11];
                            if (!readFully(in, tagHead, 0, 11)) break; // 突发流正常 EOF
                            int type = tagHead[0] & 0xFF;
                            int size = ((tagHead[1] & 0xFF) << 16) | ((tagHead[2] & 0xFF) << 8) | (tagHead[3] & 0xFF);
                            if (size < 0 || size > 4 * 1024 * 1024)
                                throw new IOException("phoenix burst bad tag size " + size);
                            byte[] tag = new byte[11 + size + 4];
                            System.arraycopy(tagHead, 0, tag, 0, 11);
                            if (!readFully(in, tag, 11, size + 4)) break; // 末尾残缺标签丢弃
                            burstBytes += tag.length;
                            // 重连突发流的脚本标签与音视频序列头不重复发，避免播放器重置
                            if (reconnects > 0 && (type == 18 || isSeqHeader(tag, type, size)))
                                continue;
                            // 重叠窗口去重：已转发过的媒体不再入队
                            if (!acceptTag(tag, type, size)) continue;
                            if (!enqueue(tag)) break;
                            burstForwardBytes += tag.length;
                        }
                        // 正常 EOF：立即重连下一突发流，不 sleep（旧版 2 秒空窗是卡顿主因）
                        SpiderDebug.log("[YSP] phoenix burst end ref=" + slug + " reason=eof"
                                + " burstBytes=" + burstBytes
                                + " fwdBytes=" + burstForwardBytes
                                + " fwdTags=" + (forwardedTags - burstForwarded0)
                                + " droppedTags=" + (droppedTags - burstDropped0)
                                + " burstMs=" + (System.currentTimeMillis() - burstStart)
                                + " queuedKB=" + (queuedBytes / 1024)
                                + " wmA=" + watermark[0] + " wmV=" + watermark[1]
                                + " reconnects=" + reconnects);
                        backoffMs = 500L;
                        // 整块都是重复窗口（上游约 2 秒发布一块，同块反复返回）：
                        // 等 800ms 再重连，别每约 350ms 把同一块下载一遍，
                        // 既无新媒体又加重上游/403 压力。
                        if (burstBytes > 0 && forwardedTags == burstForwarded0 && !closed) {
                            try { Thread.sleep(800L); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt(); break;
                            }
                        }
                    } catch (Exception ex) {
                        if (closed) { endReason = "client-close"; break; }
                        if (!phIsCurrent(slug, generation)) { endReason = "superseded"; break; }
                        SpiderDebug.log("[YSP] phoenix burst fail ref=" + slug + " err=" + ex.getMessage()
                                + " queuedKB=" + (queuedBytes / 1024) + " reconnects=" + reconnects);
                        // 真失败才退避；api 限流冷却等冷却结束（上限 70 秒），不连打
                        long wait = ex instanceof PhoenixCooldown
                                ? Math.min(((PhoenixCooldown) ex).waitMs + 500L, 70_000L) : backoffMs;
                        backoffMs = Math.min(backoffMs * 2, 15_000L);
                        try { Thread.sleep(wait); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt(); break;
                        }
                    } finally {
                        if (in != null) { try { in.close(); } catch (Exception ignored) { } in = null; }
                        upstream = null;
                    }
                }
            } finally {
                synchronized (queue) {
                    producerDone = true;
                    queue.notifyAll();
                }
            }
        }

        /** 起播攒缓冲：队列媒体跨度达约 8 秒（或等满 15 秒/生产者结束）才开始供流。 */
        private void awaitPrebuffer() {
            long deadline = System.currentTimeMillis() + PREBUFFER_MAX_WAIT_MS;
            synchronized (queue) {
                while (!closed && !producerDone && System.currentTimeMillis() < deadline) {
                    long span = (firstQueuedTs >= 0 && lastQueuedTs >= 0)
                            ? Math.max(0, (int) (lastQueuedTs - firstQueuedTs)) : 0;
                    if (span >= PREBUFFER_MEDIA_MS) break;
                    try { queue.wait(200L); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt(); break;
                    }
                }
            }
            long span = (firstQueuedTs >= 0 && lastQueuedTs >= 0)
                    ? Math.max(0, (int) (lastQueuedTs - firstQueuedTs)) : 0;
            SpiderDebug.log("[YSP] phoenix prebuffer ref=" + slug + " mediaMs=" + span
                    + " queuedKB=" + (queuedBytes / 1024)
                    + " waitMs=" + (System.currentTimeMillis() - startAt));
        }

        private boolean fill() {
            if (!prebuffered) { prebuffered = true; awaitPrebuffer(); }
            synchronized (queue) {
                while (queue.isEmpty()) {
                    if (closed || producerDone) {
                        if (!ended) {
                            ended = true;
                            if (closed) endReason = "client-close";
                            SpiderDebug.log("[YSP] phoenix relay end ref=" + slug + " reason=" + endReason
                                    + " bytes=" + served
                                    + " durMs=" + (System.currentTimeMillis() - startAt)
                                    + " reconnects=" + reconnects);
                        }
                        return false;
                    }
                    try { queue.wait(1_000L); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt(); return false;
                    }
                }
                buf = queue.pollFirst();
                queuedBytes -= buf.length;
                pos = 0;
                long ts = tagTs(buf);
                if (ts >= 0 && (lastServedTs < 0 || (int) (ts - lastServedTs) > 0))
                    lastServedTs = ts;
                queue.notifyAll();
            }
            // 不匀速供流：对齐 ysp 边读边转发，让播放器自己攒缓冲吸收抖动。
            // v5 匀速把缓冲留在代理队列里，播放器侧水位≈0，上游一抖就卡
            // （真机日志 aheadMs=8000 但 supply rateKbps=70、13 秒 client-close）。
            long now = System.currentTimeMillis();
            if (now - lastLogAt >= 10_000L) {
                long rateKbps = (served - lastLogServed) * 8 / Math.max(1, now - lastLogAt);
                SpiderDebug.log("[YSP] phoenix supply ref=" + slug + " rateKbps=" + rateKbps
                        + " queuedKB=" + (queuedBytes / 1024) + " aheadMs=" + aheadMs()
                        + " droppedTags=" + droppedTags
                        + " wmA=" + watermark[0] + " wmV=" + watermark[1]
                        + " reconnects=" + reconnects);
                lastLogAt = now;
                lastLogServed = served;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            while (pos >= buf.length) {
                if (!fill()) return -1;
            }
            int n = Math.min(len, buf.length - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            served += n;
            return n;
        }

        @Override
        public void close() {
            closed = true;
            endReason = "client-close";
            InputStream cur = upstream;
            if (cur != null) { try { cur.close(); } catch (Exception ignored) { } }
            synchronized (queue) { queue.notifyAll(); }
            if (!ended) {
                ended = true;
                SpiderDebug.log("[YSP] phoenix relay end ref=" + slug + " reason=client-close"
                        + " bytes=" + served + " durMs=" + (System.currentTimeMillis() - startAt)
                        + " reconnects=" + reconnects);
            }
        }
    }

    private static Object[] phoenixStream(String slug) {
        Extra e = slug == null ? null : EXTRA_BY_SLUG.get(slug);
        if (e == null || e.key == null || !e.key.startsWith("ph:")) return error(404, "unknown channel");
        String liveId = e.key.substring(3);
        try {
            if (!phAvailable(liveId)) {
                SpiderDebug.log("[YSP] phoenix unavailable ref=" + e.slug);
                return error(404, "phoenix unavailable");
            }
            int generation = phNextGeneration(e.slug);
            YspHttp.StreamResult stream = phOpenBurst(e.slug, liveId);
            SpiderDebug.log("[YSP] phoenix stream ref=" + e.slug + " quality=hd(480p guest) relay=pipeline-v6-ysp-style ticket-cache");
            Map<String, String> respHeaders = new HashMap<>();
            respHeaders.put("Cache-Control", "no-store");
            return new Object[]{200, "video/x-flv",
                    new PhoenixRelay(e.slug, liveId, generation, stream.stream), respHeaders};
        } catch (Throwable ex) {
            SpiderDebug.log("[YSP] phoenix failed ref=" + e.slug + " err=" + ex.getMessage());
            return error(502, "phoenix failed: " + ex.getMessage());
        }
    }

    private static String proxyUrl(Def def, String absolute, boolean cast, String fallbackExt) {
        if (!absolute.startsWith("http://") && !absolute.startsWith("https://")) return absolute;
        String keyUrl = cast ? stripQuery(absolute) : absolute;
        String key = "s" + md5(def.ref() + "|" + keyUrl).substring(0, 16);
        RegistryEntry entry = new RegistryEntry();
        entry.url = absolute;
        entry.ref = def.ref();
        entry.headers = cast ? CAST_HEADERS.get(def.ref()) : null;
        entry.ignoreQuery = cast;
        entry.expiresAt = System.currentTimeMillis() + 600_000L;
        synchronized (REGISTRY) {
            REGISTRY.remove(key);
            REGISTRY.put(key, entry);
            if (REGISTRY.size() > 5000) {
                long now = System.currentTimeMillis();
                Iterator<Map.Entry<String, RegistryEntry>> it = REGISTRY.entrySet().iterator();
                while (it.hasNext() && REGISTRY.size() > 5000) {
                    if (it.next().getValue().expiresAt < now) it.remove();
                }
                it = REGISTRY.entrySet().iterator();
                while (it.hasNext() && REGISTRY.size() > 5000) {
                    it.next();
                    it.remove();
                }
            }
        }
        String ext = extensionOf(absolute, fallbackExt);
        return Proxy.getUrl() + "?do=ysp&type=seg&key=" + key + "&ext=" + ext;
    }

    private static RegistryEntry registryLookup(String key) {
        if (key == null) return null;
        synchronized (REGISTRY) {
            RegistryEntry entry = REGISTRY.remove(key);
            if (entry == null) return null;
            if (entry.expiresAt < System.currentTimeMillis()) return null;
            entry.expiresAt = System.currentTimeMillis() + 600_000L;
            REGISTRY.put(key, entry);
            return entry;
        }
    }

    private static String extensionOf(String url, String fallback) {
        String name = YspManifest.fileName(url);
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1).toLowerCase();
            if (ext.equals("webvtt")) ext = "vtt";
            if (ext.equals("ts") || ext.equals("m3u8") || ext.equals("aac") || ext.equals("mp3")
                    || ext.equals("mp4") || ext.equals("m4s") || ext.equals("m4a")
                    || ext.equals("vtt") || ext.equals("key")) return ext;
        }
        return fallback;
    }

    private static String stripQuery(String url) {
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    private static String md5(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }

    // ---------- 403 重签取新分片 ----------

    private static String freshCastSegmentUrl(Def def, String seq) {
        if (def.liveId == null) return null;
        Semaphore lock = refLock(def.ref());
        lock.acquireUninterruptibly();
        try {
            long deadline = System.currentTimeMillis() + 4_000L;
            List<String> urls;
            CastTicket ticket = CAST_TICKETS.get(def.ref());
            long now = System.currentTimeMillis();
            if (ticket != null && now - ticket.at < CAST_TICKET_TTL_MS) {
                urls = Collections.singletonList(ticket.url);
            } else {
                YspCast.GATE.acquireUninterruptibly();
                YspCast.StreamResult stream;
                try {
                    stream = YspCast.castUrls(def.liveId);
                } finally {
                    YspCast.GATE.release();
                }
                if (stream != null) {
                    CastTicket fresh = new CastTicket();
                    fresh.url = stream.url;
                    fresh.headers = stream.headers;
                    fresh.at = System.currentTimeMillis();
                    CAST_TICKETS.put(def.ref(), fresh);
                    CAST_HEADERS.put(def.ref(), stream.headers);
                    urls = Collections.singletonList(stream.url);
                } else if (ticket != null && now - ticket.at < CAST_TICKET_STALE_MS) {
                    urls = Collections.singletonList(ticket.url);
                } else {
                    return null;
                }
            }
            Map<String, String> headers = upstreamHeaders(def);
            for (String url : urls) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 500) break;
                String[] result;
                try {
                    result = fetchManifest(url, headers, Math.min(3_000L, remaining));
                } catch (Exception e) {
                    return null;
                }
                String picked = pickSegment(result[0], result[1], seq);
                if (picked != null) return picked;
            }
            return null;
        } finally {
            lock.release();
        }
    }

    private static String pickSegment(String text, String baseUrl, String wantSeq) {
        long want;
        try {
            want = Long.parseLong(wantSeq);
        } catch (Exception e) {
            return null;
        }
        Pattern pattern = Pattern.compile("[-_](\\d+)\\.[A-Za-z0-9]+$");
        String bestGreater = null;
        long bestGreaterSeq = Long.MAX_VALUE;
        String last = null;
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            String absolute = YspManifest.resolve(baseUrl, trimmed);
            last = absolute;
            Matcher matcher = pattern.matcher(YspManifest.fileName(absolute));
            if (!matcher.find()) continue;
            long seq = Long.parseLong(matcher.group(1));
            if (seq == want) return absolute;
            if (seq > want && seq < bestGreaterSeq) {
                bestGreaterSeq = seq;
                bestGreater = absolute;
            }
        }
        return bestGreater != null ? bestGreater : last;
    }

    private static Semaphore refLock(String ref) {
        Semaphore lock = REF_LOCKS.get(ref);
        if (lock == null) {
            lock = new Semaphore(1);
            Semaphore prev = REF_LOCKS.putIfAbsent(ref, lock);
            if (prev != null) lock = prev;
        }
        return lock;
    }

    private static String contentType(String ext) {
        if ("m3u8".equals(ext)) return "application/vnd.apple.mpegurl; charset=utf-8";
        if ("key".equals(ext)) return "application/octet-stream";
        if ("mp4".equals(ext) || "m4s".equals(ext)) return "video/mp4";
        if ("aac".equals(ext)) return "audio/aac";
        if ("mp3".equals(ext)) return "audio/mpeg";
        return "video/mp2t";
    }

    private static Object[] error(int code, String message) {
        return new Object[]{code, "text/plain; charset=utf-8",
                new ByteArrayInputStream((message == null ? "" : message).getBytes(StandardCharsets.UTF_8))};
    }
}
