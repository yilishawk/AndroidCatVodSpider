package com.github.catvod.spider;

import com.github.catvod.utils.ProxyVideo;
import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * saileitv (com.saileitv v1.3.2) live source bridge for CatVod Local Proxy.
 *
 * Requires the saileitv app to be installed and running on the same device,
 * because 127.0.0.1:48881 is a local tunnel listener started inside its process.
 *
 * Actions dispatched from Proxy.proxy():
 *   do=sailei                       -> complete M3U with 7 groups / 544 channels
 *   do=saileiPlay&channelId=<id>    -> sign headers, checkout, follow 302s, stream
 *
 * All source strings are ASCII so javac works on any platform encoding.
 */
public class SaileiLiveProxy {

    private static final String LOCAL = "http://127.0.0.1:48881";
    private static final String SELF_PROXY = "http://127.0.0.1:9978/proxy";
    private static final String APP_UA = "com.saileitv/1.3.2 (1)";
    private static final String PLAYER_UA = "ExoPlayer";
    private static final String TOKEN_SECRET = "saileitv_app_secret_";
    // From FlutterSharedPreferences flutter.x_user_id on the test device.
    // If a target device binds user-id to install, replace with that device's value.
    private static final String USER_ID = "c7c7dd55-64c1-442d-b204-de5443fa8f43";
    private static final int MAX_HOPS = 10;
    private static final long M3U_CACHE_MS = 5 * 60 * 1000L;

    private static volatile String cachedM3u = null;
    private static volatile long cachedAt = 0L;

    public static Object[] proxy(Map<String, String> params) {
        String action = params.get("do");
        if ("sailei".equals(action)) {
            String m3u = getM3u();
            if (m3u == null) return err(502, "saileitv local proxy 48881 unavailable");
            return new Object[]{200, "text/plain; charset=utf-8",
                    new ByteArrayInputStream(m3u.getBytes(StandardCharsets.UTF_8))};
        }
        if ("saileiPlay".equals(action)) {
            String cid = params.get("channelId");
            if (cid == null || cid.trim().isEmpty()) return err(400, "Missing channelId");
            String real = resolve(cid.trim());
            if (real == null) return err(502, "Cannot resolve stream for " + cid);
            SpiderDebug.log("[sailei] " + cid + " -> " + real);
            try {
                return ProxyVideo.proxy(real, new HashMap<String, String>());
            } catch (Exception e) {
                SpiderDebug.log("[sailei] ProxyVideo failed: " + e.getMessage());
                return err(502, "proxy stream failed: " + e.getMessage());
            }
        }
        return err(400, "Unknown sailei action");
    }

    /** Complete grouped M3U; keeps last good copy for 5 min when the app is briefly gone. */
    public static String getM3u() {
        long now = System.currentTimeMillis();
        if (cachedM3u != null && now - cachedAt < M3U_CACHE_MS) return cachedM3u;
        try {
            Map<String, String> h = new HashMap<String, String>();
            h.put("User-Agent", APP_UA);
            String body = httpBody(LOCAL + "/m3u", h, 400000);
            if (body == null || body.length() < 20) return cachedM3u;
            String m3u = buildM3u(body);
            if (m3u != null && m3u.contains("#EXTINF:")) {
                cachedM3u = m3u;
                cachedAt = now;
                return m3u;
            }
        } catch (Exception e) {
            SpiderDebug.log("[sailei] getM3u failed: " + e.getMessage());
        }
        return cachedM3u;
    }

    /** Resolve a channelId to the final CDN URL by signing checkout + following 302s. */
    public static String resolve(String channelId) {
        try {
            long ts = System.currentTimeMillis();
            String token = md5(TOKEN_SECRET + ts);
            Map<String, String> h = appHeaders(token, ts);
            String json = httpBody(LOCAL + "/checkout?channelId=" + channelId, h, 4096);
            if (json == null) return null;
            Matcher sm = Pattern.compile("\"streamUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
            if (!sm.find()) {
                SpiderDebug.log("[sailei] no streamUrl: " + json);
                return null;
            }
            String streamUrl = unescape(sm.group(1));
            return follow(streamUrl);
        } catch (Exception e) {
            SpiderDebug.log("[sailei] resolve failed: " + e.getMessage());
            return null;
        }
    }

    private static String buildM3u(String body) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        int count = 0;
        Matcher sec = Pattern.compile("\\{\"title\":\"([^\"]*)\",\"items\":\\[").matcher(body);
        while (sec.find()) {
            String group = clean(unescape(sec.group(1)));
            int start = sec.end();
            int end = body.indexOf("]}", start);
            if (end < 0) end = body.length();
            Matcher it = Pattern.compile("\\{\"name\":\"([^\"]*)\",\"channelId\":\"([^\"]+)\"(?:,\"icon_url\":\"([^\"]*)\")?")
                    .matcher(body.substring(start, end));
            while (it.find()) {
                String name = clean(unescape(it.group(1)));
                String id = unescape(it.group(2));
                String icon = it.group(3) == null ? "" : unescape(it.group(3));
                sb.append("#EXTINF:-1 tvg-id=\"").append(id).append("\" tvg-logo=\"")
                  .append(icon).append("\" group-title=\"").append(group)
                  .append("\",").append(name).append("\n");
                sb.append(SELF_PROXY).append("?do=saileiPlay&channelId=").append(id).append("\n");
                count++;
            }
        }
        SpiderDebug.log("[sailei] built M3U: " + count + " channels");
        return count > 0 ? sb.toString() : null;
    }

    /** Manual redirect following: JDK does not auto-follow http <-> https across protocols. */
    private static String follow(String startUrl) throws Exception {
        String cur = startUrl;
        for (int hop = 1; hop <= MAX_HOPS; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", PLAYER_UA);
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            String ct = c.getHeaderField("Content-Type");
            if (code >= 300 && code < 400 && loc != null) {
                c.disconnect();
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            boolean isStream = ct != null && (ct.toLowerCase(Locale.US).contains("mpegurl")
                    || ct.toLowerCase(Locale.US).contains("video/")
                    || ct.toLowerCase(Locale.US).contains("octet-stream"));
            c.disconnect();
            if (code == 200 && isStream) return cur;
            SpiderDebug.log("[sailei] follow stop at hop " + hop + " code=" + code + " ct=" + ct);
            return null;
        }
        return null;
    }

    private static Map<String, String> appHeaders(String token, long ts) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("User-Agent", APP_UA);
        h.put("x-app-token", token);
        h.put("x-timestamp", String.valueOf(ts));
        h.put("x-user-id", USER_ID);
        return h;
    }

    private static String httpBody(String url, Map<String, String> headers, int maxBytes) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestMethod("GET");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) { c.disconnect(); return null; }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0 && bo.size() < maxBytes) bo.write(buf, 0, Math.min(n, maxBytes - bo.size()));
        in.close();
        c.disconnect();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static String unescape(String s) {
        return s.replace("\\u002F", "/").replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String clean(String s) {
        return s.replace("\"", "'").replace("\r", " ").replace("\n", " ");
    }

    private static Object[] err(int code, String msg) {
        return new Object[]{code, "text/plain; charset=utf-8",
                new ByteArrayInputStream(msg.getBytes(StandardCharsets.UTF_8))};
    }
}
