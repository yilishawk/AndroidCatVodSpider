package com.github.catvod.spider;

import android.content.Context;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.TmdbUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
* 独播优选：DuBoKu 展示（home/分类/搜索）+ 自身线路，另补 Czzyv / GuaZi / JP / Sini 四源线路。
* 独立新类，原 DuBoKu/Czzyv/GuaZi/JP 文件不动。
*
* 详情：先取 DuBoKu 详情（片名+年份+元数据+自身线路，线路名固定「独播库」可排序）。
* 没排线路时独播库自身线路做主线路先返回先播，不等三源搜索，橙子/瓜子/九州后台渐进补；
* 排了线路时排第一的源（含独播库）搜索先行做主源，其余后台补，壳子轮询
* progressiveLines(token) 取增量组（与 DoubanWsyzy 同协议）；
* 主源没匹配自动退下一家；壳子不支持渐进时同步等齐（截止 SYNC_DEADLINE_MS）一次性返回。
* 播放：集 id 带源前缀（DB|/CZ|/GZ|/JP|/SN|），playerContent 按前缀委托对应源（含其解析）。
*/
public class DuBoKuPlus extends Spider {

private final DuBoKu display = new DuBoKu();
private final Czzyv czzyv = new Czzyv();
private final GuaZi guazi = new GuaZi();
private final JP jp = new JP();
private final Sini sini = new Sini();

private static final long PROGRESSIVE_DEADLINE_MS = 30000;
private static final long PROGRESSIVE_KEEP_MS = 120000;
private static final long SYNC_DEADLINE_MS = 10000;
private static final ConcurrentHashMap<String, Session> SESSIONS = new ConcurrentHashMap<>();
private static final AtomicLong SEQ = new AtomicLong();
private static volatile Boolean progressiveSupportedCache = null;
private static volatile List<String> flagOrder = new ArrayList<>();

private static class Source {
final String key; // 集 id 前缀
final String label; // 线路名（与源详情 vod_play_from 一致）
final Spider spider;
final boolean trustSearch; // 标题语言与展示名不一致的源（Sini 英文标题）：信任搜索结果，只用年份复核
Source(String key, String label, Spider spider) {
this(key, label, spider, false);
}
Source(String key, String label, Spider spider, boolean trustSearch) {
this.key = key; this.label = label; this.spider = spider; this.trustSearch = trustSearch;
}
}

private List<Source> sources() {
// 默认顺序：独播库自身线路第一（展示源搜索/详情先行），三源随后补
return Arrays.asList(
new Source("DB", "独播库", display),
new Source("CZ", "橙子影视", czzyv),
new Source("GZ", "瓜子线路", guazi),
new Source("JP", "九州空间", jp),
new Source("SN", "SiniTV", sini, true));
}

private static class Session {
final String token;
final String title;
final long createdAt;
final int total;
int remaining;
final List<String[]> pending = new ArrayList<>();
ExecutorService pool;
Session(String token, String title, int total) {
this.token = token; this.title = title;
this.createdAt = System.currentTimeMillis();
this.total = total; this.remaining = total;
}
}

@Override
public void init(Context context, String extend) throws Exception {
// Czzyv.init 会联网解析最新域名，放后台不阻塞站点初始化；默认域名可先用
new Thread(new Runnable() {
@Override public void run() {
try { czzyv.init(null, null);}
catch (Throwable e) { SpiderDebug.log("[独播优选] czzyv init failed err=" + e.getMessage());}
}
}).start();
}

@Override
public String homeContent(boolean filter) throws Exception {
return display.homeContent(filter);
}

@Override
public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
return display.categoryContent(tid, pg, filter, extend);
}

@Override
public String searchContent(String key, boolean quick) throws Exception {
return display.searchContent(key, quick);
}

/** 壳子在 detailContent 前反射调用：用户自定义线路名顺序，谁排第一谁做主源。 */
public void b6SetFlagOrder(String json) {
try {
List<String> names = new ArrayList<>();
if (json!= null &&!json.trim().isEmpty()) {
JSONArray arr = new JSONArray(json);
for (int i = 0; i < arr.length(); i++) {
String name = arr.optString(i).trim();
if (!name.isEmpty() &&!names.contains(name)) names.add(name);
}
}
flagOrder = names;
SpiderDebug.log("[独播优选] flag order=" + names);
} catch (Throwable e) {
SpiderDebug.log("[独播优选] flag order parse failed err=" + e.getClass().getSimpleName()
+ ": " + e.getMessage() + " keep=" + flagOrder);
}
}

private List<Source> orderedSources() {
List<Source> all = new ArrayList<>(sources());
final List<String> order = flagOrder;
if (order == null || order.isEmpty()) return all;
final java.util.Map<Source, Integer> rank = new HashMap<>();
for (Source src: all) {
int r = Integer.MAX_VALUE;
for (int i = 0; i < order.size(); i++) {
String n = order.get(i).trim();
if (n.startsWith("[")) {
int end = n.indexOf(']');
if (end > 1) n = n.substring(1, end).trim();
}
if (src.label.equals(n)) { r = i; break;}
}
rank.put(src, r);
}
Collections.sort(all, new Comparator<Source>() {
@Override public int compare(Source a, Source b) {
int ra = rank.get(a), rb = rank.get(b);
return ra < rb? -1: (ra == rb? 0: 1);
}
});
return all;
}

@Override
public String detailContent(List<String> ids) throws Exception {
long t0 = System.currentTimeMillis();
String displayDetail = display.detailContent(ids);
JSONObject meta = firstVod(displayDetail);
if (meta == null) return displayDetail;
String title = meta.optString("vod_name").trim();
String year = yearOf(meta.optString("vod_year"));
if (title.isEmpty()) return displayDetail;
// 独播库自身线路（详情已拿到，不再搜索）；集 id 加 DB| 前缀
List<String[]> displayLines = linesOf(new Source("DB", "独播库", display), meta);
SpiderDebug.log("[独播优选] display lines=" + displayLines.size() + " title=" + title);

List<Source> ordered = orderedSources();
Source winner = null;
List<String[]> winnerLines = null;
List<Source> background = new ArrayList<>();
for (int i = 0; i < ordered.size(); i++) {
Source src = ordered.get(i);
List<String[]> lines = matchSource(src, title, year, displayLines);
if (lines!= null &&!lines.isEmpty()) {
winner = src;
winnerLines = lines;
background = new ArrayList<>(ordered.subList(i + 1, ordered.size()));
break;
}
SpiderDebug.log("[独播优选] src=" + src.label + " no match title=" + title + " next");
}
if (winner == null) {
SpiderDebug.log("[独播优选] no source matched title=" + title + " fallback display detail");
return displayDetail;
}

List<String[]> allLines = new ArrayList<>(winnerLines);
String token = null;
if (!background.isEmpty()) {
if (progressiveSupported()) {
token = startProgressive(background, title, year, displayLines);
} else {
allLines.addAll(collectSync(background, title, year, displayLines));
}
}
// 元数据用 DuBoKu 展示侧，线路为独播库自身 + 三源（按排序）
meta.put("vod_play_from", joinFrom(allLines));
meta.put("vod_play_url", joinUrl(allLines));
if (token!= null) meta.put("b6_progressive", token);
JSONObject result = new JSONObject();
result.put("list", new JSONArray().put(meta));
SpiderDebug.log("[独播优选] detail title=" + title + " year=" + year + " main src=" + winner.label
+ " mainLines=" + winnerLines.size() + " totalLines=" + allLines.size()
+ " background=" + labels(background) + " token=" + token
+ " cost=" + (System.currentTimeMillis() - t0) + "ms");
return result.toString();
}

/** 壳子轮询取增量线路组（与 DoubanWsyzy 同协议）。 */
public String progressiveLines(String token) {
try {
cleanupSessions();
Session session = token == null? null: SESSIONS.get(token);
if (session == null) {
SpiderDebug.log("[独播优选] progressive poll unknown token=" + token + " done=true");
return progressiveJson(true, new ArrayList<String[]>());
}
List<String[]> drained;
boolean done;
int remaining;
synchronized (session) {
drained = new ArrayList<>(session.pending);
session.pending.clear();
remaining = session.remaining;
done = remaining <= 0 || System.currentTimeMillis() - session.createdAt > PROGRESSIVE_DEADLINE_MS;
}
if (done && remaining > 0 && session.pool!= null) session.pool.shutdownNow();
SpiderDebug.log("[独播优选] progressive poll token=" + token + " title=" + session.title
+ " groups=" + drained.size() + " remaining=" + remaining + "/" + session.total + " done=" + done);
return progressiveJson(done, drained);
} catch (Throwable e) {
SpiderDebug.log("[独播优选] progressive poll failed token=" + token + " err="
+ e.getClass().getSimpleName() + ": " + e.getMessage());
return "{\"done\":true,\"vod_play_from\":\"\",\"vod_play_url\":\"\"}";
}
}

@Override
public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
if (id!= null && id.startsWith("DB|")) return display.playerContent(flag, id.substring(3), vipFlags);
if (id!= null && id.startsWith("CZ|")) return czzyv.playerContent(flag, id.substring(3), vipFlags);
if (id!= null && id.startsWith("GZ|")) return guazi.playerContent(flag, id.substring(3), vipFlags);
if (id!= null && id.startsWith("JP|")) return jp.playerContent(flag, id.substring(3), vipFlags);
if (id!= null && id.startsWith("SN|")) return sini.playerContent(flag, id.substring(3), vipFlags);
// 无前缀：按线路名分发，兜底独播库自身线路
if ("独播库".equals(flag)) return display.playerContent(flag, id, vipFlags);
if ("橙子影视".equals(flag)) return czzyv.playerContent(flag, id, vipFlags);
if ("瓜子线路".equals(flag)) return guazi.playerContent(flag, id, vipFlags);
if ("九州空间".equals(flag)) return jp.playerContent(flag, id, vipFlags);
if ("SiniTV".equals(flag)) return sini.playerContent(flag, id, vipFlags);
return display.playerContent(flag, id, vipFlags);
}

// ---- 三源匹配：search -> 候选打分（片名+年份）-> detail 取线路 ----

private List<String[]> matchSource(Source src, String title, String year, List<String[]> displayLines) {
if ("DB".equals(src.key)) {
// 独播库自身线路已在展示详情里，不搜索、不等待
if (displayLines!= null &&!displayLines.isEmpty()) {
SpiderDebug.log("[独播优选] src=独播库 own lines=" + displayLines.size() + " title=" + title);
return displayLines;
}
SpiderDebug.log("[独播优选] src=独播库 own lines empty title=" + title);
return null;
}
try {
String search = src.spider.searchContent(title, false);
JSONArray list = listOf(search);
if (src.trustSearch) return matchTrustSearch(src, title, year,
list == null ? new JSONArray() : list);
if (list == null || list.length() == 0) {
SpiderDebug.log("[独播优选] src=" + src.label + " search empty title=" + title);
return null;
}
List<JSONObject> candidates = new ArrayList<>();
for (int i = 0; i < list.length(); i++) {
JSONObject item = list.optJSONObject(i);
if (item!= null && score(title, year, item.optString("vod_name"),
yearOf(item.optString("vod_year"))) >= 60) candidates.add(item);
}
Collections.sort(candidates, new Comparator<JSONObject>() {
@Override public int compare(JSONObject a, JSONObject b) {
return score(title, year, b.optString("vod_name"), yearOf(b.optString("vod_year")))
- score(title, year, a.optString("vod_name"), yearOf(a.optString("vod_year")));
}
});
List<String[]> best = null;
int bestScore = 0;
String bestName = "";
// 搜索结果常无年份（橙子/九州），取前 3 候选详情用详情年份复核
for (int i = 0; i < Math.min(3, candidates.size()); i++) {
JSONObject cand = candidates.get(i);
String candId = cand.optString("vod_id");
if (candId.isEmpty()) continue;
JSONObject detail = firstVod(src.spider.detailContent(Arrays.asList(candId)));
if (detail == null) continue;
List<String[]> lines = linesOf(src, detail);
if (lines.isEmpty()) continue;
int s = score(title, year, detail.optString("vod_name").isEmpty()
? cand.optString("vod_name"): detail.optString("vod_name"),
yearOf(detail.optString("vod_year")));
SpiderDebug.log("[独播优选] src=" + src.label + " candidate=" + cand.optString("vod_name")
+ " detailYear=" + detail.optString("vod_year") + " score=" + s + " lines=" + lines.size());
if (s > bestScore) { bestScore = s; best = lines; bestName = cand.optString("vod_name");}
if (bestScore >= 120) break;
}
if (best!= null && bestScore >= 70) {
SpiderDebug.log("[独播优选] src=" + src.label + " matched=" + bestName
+ " score=" + bestScore + " lines=" + best.size() + " title=" + title);
return best;
}
SpiderDebug.log("[独播优选] src=" + src.label + " no exact title=" + title
+ " candidates=" + candidates.size() + " bestScore=" + bestScore);
return null;
} catch (Throwable e) {
SpiderDebug.log("[独播优选] src=" + src.label + " match failed title=" + title + " err="
+ e.getClass().getSimpleName() + ": " + e.getMessage());
return null;
}
}

/** 信任搜索源（Sini）：站内标题为英文/印尼语，片名打分会误杀，故跳过片名比对，
 * 按搜索相关性顺序取前 5 候选详情复核：展示与详情年份都有且不一致才拒绝该候选；
 * 任一年份缺失无法复核时信任搜索结果接受（日志标注 unverified）。 */
private List<String[]> matchTrustSearch(Source src, String title, String year, JSONArray list) throws Exception {
List<String[]> lines = trustCandidates(src, title, year, list);
if (lines != null) return lines;
// 中文名在 Sini 索引里没命中（或年份全不符）时兜底：TMDB 换英文名再搜一次，
// Sini 标题本就是英文（如两京十五日 -> River of No Return），年份复核不变。
// TMDB 不通时 getEnTitle 返回原名，与 title 相同则不再重复搜索。
String en = TmdbUtil.getEnTitle(title);
if (en != null && !en.trim().isEmpty() && !en.trim().equals(title)) {
SpiderDebug.log("[独播优选] src=" + src.label + " trust-search fallback en title=" + en);
JSONArray enList = listOf(src.spider.searchContent(en.trim(), false));
if (enList != null && enList.length() > 0) return trustCandidates(src, title, year, enList);
}
return null;
}

private List<String[]> trustCandidates(Source src, String title, String year, JSONArray list) throws Exception {
for (int i = 0; i < Math.min(5, list.length()); i++) {
JSONObject cand = list.optJSONObject(i);
if (cand == null) continue;
String candId = cand.optString("vod_id");
if (candId.isEmpty()) continue;
JSONObject detail = firstVod(src.spider.detailContent(Arrays.asList(candId)));
if (detail == null) continue;
List<String[]> lines = linesOf(src, detail);
if (lines.isEmpty()) continue;
String detailYear = yearOf(detail.optString("vod_year"));
if (!year.isEmpty() && !detailYear.isEmpty() && !year.equals(detailYear)) {
SpiderDebug.log("[独播优选] src=" + src.label + " trust-search reject candidate="
+ cand.optString("vod_name") + " detailYear=" + detailYear + " displayYear=" + year);
continue;
}
SpiderDebug.log("[独播优选] src=" + src.label + " trust-search matched=" + cand.optString("vod_name")
+ " detailYear=" + detailYear + " displayYear=" + year
+ (year.isEmpty() || detailYear.isEmpty() ? " year-unverified" : " year-ok")
+ " lines=" + lines.size() + " title=" + title);
return lines;
}
SpiderDebug.log("[独播优选] src=" + src.label + " trust-search no match title=" + title
+ " candidates=" + list.length());
return null;
}

private static int score(String title, String year, String candName, String candYear) {
String a = normalize(title), b = normalize(candName);
if (a.isEmpty() || b.isEmpty()) return 0;
int s;
if (a.equals(b)) s = 100;
else if (a.contains(b) || b.contains(a)) s = 60;
else return 0;
if (!year.isEmpty() &&!candYear.isEmpty()) s += year.equals(candYear)? 20: -40;
return s;
}

private static String normalize(String s) {
if (s == null) return "";
return s.toLowerCase().replaceAll("[\\s《》\\[\\]()（）·・\\-_:：,，.。!！?？'\"/\\\\]", "");
}

private static String yearOf(String s) {
if (s == null) return "";
java.util.regex.Matcher m = java.util.regex.Pattern.compile("(19|20)\\d{2}").matcher(s);
return m.find()? m.group(): "";
}

/** 详情 vod -> 线路组 [线路名, 集串]，集 id 加源前缀供播放分发。 */
private static List<String[]> linesOf(Source src, JSONObject vod) {
List<String[]> out = new ArrayList<>();
String[] froms = vod.optString("vod_play_from").split("\\$\\$\\$");
String[] urls = vod.optString("vod_play_url").split("\\$\\$\\$");
for (int i = 0; i < Math.min(froms.length, urls.length); i++) {
String from = froms[i].trim();
String url = urls[i].trim();
if (from.isEmpty() || url.isEmpty()) continue;
StringBuilder sb = new StringBuilder();
for (String ep: url.split("#")) {
int dollar = ep.indexOf('$');
if (dollar <= 0 || dollar == ep.length() - 1) continue;
if (sb.length() > 0) sb.append('#');
sb.append(ep.substring(0, dollar)).append('$')
.append(src.key).append('|').append(ep.substring(dollar + 1));
}
if (sb.length() > 0) out.add(new String[]{from, sb.toString()});
}
return out;
}

// ---- 渐进收集（同 DoubanWsyzy 协议） ----

private String startProgressive(final List<Source> background, final String title, final String year, final List<String[]> displayLines) {
cleanupSessions();
final String token = "b6p-" + System.currentTimeMillis() + "-" + SEQ.incrementAndGet();
final Session session = new Session(token, title, background.size());
ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, background.size()));
session.pool = pool;
SESSIONS.put(token, session);
for (final Source src: background) {
pool.submit(new Runnable() {
@Override public void run() {
List<String[]> lines = new ArrayList<>();
try {
List<String[]> matched = matchSource(src, title, year, displayLines);
if (matched!= null) lines = matched;
} catch (Throwable e) {
SpiderDebug.log("[独播优选] progressive src failed src=" + src.label
+ " err=" + e.getClass().getSimpleName() + ": " + e.getMessage());
}
int remaining;
synchronized (session) {
session.pending.addAll(lines);
session.remaining--;
remaining = session.remaining;
}
SpiderDebug.log("[独播优选] progressive src done src=" + src.label + " title=" + title
+ " groups=" + lines.size() + " remaining=" + remaining + "/" + session.total
+ " token=" + token);
if (remaining <= 0 && session.pool!= null) session.pool.shutdown();
}
});
}
return token;
}

private List<String[]> collectSync(List<Source> background, String title, String year, List<String[]> displayLines) {
List<String[]> out = new ArrayList<>();
String token = startProgressive(background, title, year, displayLines);
Session session = SESSIONS.get(token);
if (session == null) return out;
long deadline = System.currentTimeMillis() + SYNC_DEADLINE_MS;
while (System.currentTimeMillis() < deadline) {
synchronized (session) {
out.addAll(session.pending);
session.pending.clear();
if (session.remaining <= 0) break;
}
try { Thread.sleep(100);} catch (InterruptedException e) {
Thread.currentThread().interrupt();
break;
}
}
synchronized (session) {
out.addAll(session.pending);
session.pending.clear();
}
SESSIONS.remove(token);
if (session.pool!= null) session.pool.shutdownNow();
SpiderDebug.log("[独播优选] sync collect title=" + title + " groups=" + out.size());
return out;
}

private boolean progressiveSupported() {
Boolean cached = progressiveSupportedCache;
if (cached!= null) return cached;
boolean supported = false;
try {
Class<?> cls = getClass().getSuperclass();
while (cls!= null &&!supported) {
try {
Method m = cls.getDeclaredMethod("b6ProgressiveSupported");
m.setAccessible(true);
Object ret = Modifier.isStatic(m.getModifiers())? m.invoke(null): m.invoke(this);
supported = Boolean.TRUE.equals(ret);
SpiderDebug.log("[独播优选] progressive probe " + cls.getName()
+ ".b6ProgressiveSupported()=" + ret);
} catch (NoSuchMethodException e) {
cls = cls.getSuperclass();
}
}
} catch (Throwable e) {
SpiderDebug.log("[独播优选] progressive probe failed err="
+ e.getClass().getSimpleName() + ": " + e.getMessage());
supported = false;
}
SpiderDebug.log("[独播优选] progressive supported=" + supported);
progressiveSupportedCache = supported;
return supported;
}

private void cleanupSessions() {
long now = System.currentTimeMillis();
for (Session session: SESSIONS.values()) {
if (now - session.createdAt > PROGRESSIVE_KEEP_MS) {
if (SESSIONS.remove(session.token) == session && session.pool!= null) {
session.pool.shutdownNow();
}
}
}
}

// ---- 工具 ----

private static JSONObject firstVod(String json) {
JSONArray list = listOf(json);
return list!= null && list.length() > 0? list.optJSONObject(0): null;
}

private static JSONArray listOf(String json) {
try {
if (json == null || json.trim().isEmpty()) return null;
return new JSONObject(json).optJSONArray("list");
} catch (Throwable e) {
return null;
}
}

private static String joinFrom(List<String[]> lines) {
StringBuilder sb = new StringBuilder();
for (String[] pair: lines) {
if (sb.length() > 0) sb.append("$$$");
sb.append(pair[0]);
}
return sb.toString();
}

private static String joinUrl(List<String[]> lines) {
StringBuilder sb = new StringBuilder();
for (String[] pair: lines) {
if (sb.length() > 0) sb.append("$$$");
sb.append(pair[1]);
}
return sb.toString();
}

private String progressiveJson(boolean done, List<String[]> groups) throws Exception {
JSONObject obj = new JSONObject();
obj.put("done", done);
obj.put("vod_play_from", joinFrom(groups));
obj.put("vod_play_url", joinUrl(groups));
return obj.toString();
}

private static String labels(List<Source> srcs) {
StringBuilder sb = new StringBuilder();
for (Source src: srcs) {
if (sb.length() > 0) sb.append(',');
sb.append(src.label);
}
return sb.toString();
}
}
