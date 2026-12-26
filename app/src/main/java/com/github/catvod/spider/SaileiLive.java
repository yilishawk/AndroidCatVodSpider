import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.File;
import java.io.PrintStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * saileitv (com.saileitv v1.3.2) live channel groups + real stream resolver.
 *
 * Runs two ways:
 *   1) On Android / TVBox: direct HTTP to 127.0.0.1:48881 (App must be running).
 *   2) On PC: auto-detects that the phone's 48881 is not directly reachable,
 *      then transparently tunnels local requests through "adb shell su -c curl".
 *
 * Usage:
 *   java SaileiLive                          # print ALL groups and ALL channels
 *   java SaileiLive --m3u out.m3u            # export complete grouped m3u
 *   java SaileiLive 65b36335                 # resolve CCTV-1 real stream URL
 *   java SaileiLive CCTV-1                   # find by name, then resolve
 *   java SaileiLive /douyu/1226741           # resolve a Douyu room
 *   java SaileiLive --base http://127.0.0.1:48881 65b36335
 */
public class SaileiLive {

    private static final String DEFAULT_BASE = "http://127.0.0.1:48881";
    private static final String APP_UA = "com.saileitv/1.3.2 (1)";
    private static final String PLAYER_UA = "ExoPlayer";
    private static final String TOKEN_SECRET = "saileitv_app_secret_";
    private static final String USER_ID = "c7c7dd55-64c1-442d-b204-de5443fa8f43";
    private static final String APP_VERSION = "1.3.2";
    private static final String ADB = "F:/SDK/platform-tools/adb.exe";
    private static final int MAX_HOPS = 12;

    private String base;
    private boolean viaAdb = false;

    public SaileiLive(String base) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public static void main(String[] args) throws Exception {
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8"));
        List<String> rest = new ArrayList<String>(Arrays.asList(args));
        String base = DEFAULT_BASE;
        if (rest.contains("--base")) {
            int i = rest.indexOf("--base");
            if (i + 1 >= rest.size()) throw new IllegalArgumentException("--base needs a URL");
            base = rest.remove(i + 1);
            rest.remove(i);
        }
        String m3uOut = null;
        if (rest.contains("--m3u")) {
            int i = rest.indexOf("--m3u");
            if (i + 1 >= rest.size()) throw new IllegalArgumentException("--m3u needs a file path");
            m3uOut = rest.remove(i + 1);
            rest.remove(i);
        }
        if (rest.contains("--adb")) { rest.remove("--adb"); }

        SaileiLive sl = new SaileiLive(base);
        sl.detectTransport();
        System.err.println("[transport] " + (sl.viaAdb ? "adb shell curl -> phone 48881" : "direct HTTP " + sl.base));

        if (m3uOut != null) {
            sl.exportM3u(m3uOut);
            return;
        }
        if (rest.isEmpty()) {
            sl.printAllGroups();
            return;
        }
        String query = rest.get(0);
        // Git Bash on Windows may rewrite "/douyu/123" into "C:/.../douyu/123"
        for (String p : new String[]{"/douyu/", "/yy/", "/huya/"}) {
            int k = query.lastIndexOf(p);
            if (k >= 0) { query = p + query.substring(k + p.length()); break; }
        }
        String channelId = query;
        if (!query.startsWith("/") && !query.matches("[0-9a-fA-F]{8,}")) {
            Channel ch = sl.findChannel(query);
            if (ch == null) {
                System.out.println("Channel not found: " + query);
                sl.printAllGroups();
                return;
            }
            System.out.println("Matched: " + ch.name + "  [" + ch.group + "]  ->  " + ch.id);
            channelId = ch.id;
        }
        sl.play(channelId);
    }

    /** Direct HTTP works on Android; on PC fall back to adb shell curl. */
    private void detectTransport() {
        try {
            httpBody(base + "/m3u", appHeaders(), 64, false);
            viaAdb = false;
        } catch (Exception e) {
            try {
                httpBody(base + "/m3u", appHeaders(), 64, true);
                viaAdb = true;
            } catch (Exception e2) {
                System.err.println("[warn] cannot reach local proxy: " + e2.getMessage());
            }
        }
    }

    private static class Channel {
        String name, id, icon, group;
        Channel(String name, String id, String icon, String group) {
            this.name = name; this.id = id; this.icon = icon; this.group = group;
        }
    }

    private static class Group {
        String title;
        List<Channel> items = new ArrayList<Channel>();
        Group(String title) { this.title = title; }
    }

    private List<Group> parseGroups() throws IOException {
        String body = httpBody(base + "/m3u", appHeaders(), 400000, viaAdb);
        List<Group> groups = new ArrayList<Group>();
        Matcher sec = Pattern.compile("\\{\"title\":\"([^\"]*)\",\"items\":\\[").matcher(body);
        while (sec.find()) {
            Group g = new Group(unescape(sec.group(1)));
            int start = sec.end();
            int end = body.indexOf("]}", start);
            if (end < 0) end = body.length();
            Matcher it = Pattern.compile("\\{\"name\":\"([^\"]*)\",\"channelId\":\"([^\"]+)\"(?:,\"icon_url\":\"([^\"]*)\")?")
                    .matcher(body.substring(start, end));
            while (it.find()) {
                String icon = it.group(3) == null ? "" : unescape(it.group(3));
                g.items.add(new Channel(unescape(it.group(1)), unescape(it.group(2)), icon, g.title));
            }
            groups.add(g);
        }
        return groups;
    }

    public void printAllGroups() throws IOException {
        List<Group> groups = parseGroups();
        int total = 0;
        System.out.println("== saileitv complete channel groups ==");
        for (int i = 0; i < groups.size(); i++) {
            Group g = groups.get(i);
            total += g.items.size();
            System.out.println("\n[" + (i + 1) + "] " + g.title + "  (" + g.items.size() + ")");
            for (int j = 0; j < g.items.size(); j++) {
                Channel c = g.items.get(j);
                System.out.println(String.format(Locale.US, "  %3d. %-28s %s", j + 1, c.name, c.id));
            }
        }
        System.out.println("\nTOTAL: " + groups.size() + " groups, " + total + " channels");
    }

    public void exportM3u(String file) throws IOException {
        List<Group> groups = parseGroups();
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        int total = 0;
        for (Group g : groups) {
            for (Channel c : g.items) {
                total++;
                sb.append("#EXTINF:-1 tvg-id=\"").append(c.id).append("\" tvg-logo=\"")
                  .append(c.icon).append("\" group-title=\"").append(g.title)
                  .append("\",").append(c.name).append("\n");
                sb.append(base).append("/checkout?channelId=").append(c.id).append("\n");
            }
        }
        FileOutputStream fo = new FileOutputStream(new File(file));
        fo.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        fo.close();
        System.out.println("Exported " + total + " channels in " + groups.size() + " groups -> " + file);
        System.out.println("Note: /checkout returns JSON with streamUrl; use play() to resolve real URL.");
    }

    public Channel findChannel(String keyword) throws IOException {
        String kw = keyword.toLowerCase(Locale.US);
        for (Group g : parseGroups()) {
            for (Channel c : g.items) {
                String n = c.name.toLowerCase(Locale.US);
                if (n.equals(kw) || n.contains(kw)) return c;
            }
        }
        return null;
    }

    /** checkout with signed headers, then follow the 302 chain to the real CDN URL */
    public String play(String channelId) throws IOException {
        long ts = System.currentTimeMillis();
        String token = md5(TOKEN_SECRET + ts);
        Map<String, String> h = appHeaders();
        h.put("x-app-token", token);
        h.put("x-timestamp", String.valueOf(ts));

        String checkoutUrl = base + "/checkout?channelId=" + channelId;
        System.out.println("== 1. CHECKOUT ==");
        System.out.println("GET " + checkoutUrl);
        System.out.println("  user-agent: " + APP_UA);
        System.out.println("  x-app-token: " + token + "  = MD5(\"" + TOKEN_SECRET + "\" + " + ts + ")");
        System.out.println("  x-user-id: " + USER_ID);
        System.out.println("  x-timestamp: " + ts);
        System.out.println("  x-app-version: " + APP_VERSION);

        String json = httpBody(checkoutUrl, h, 4096, viaAdb);
        System.out.println("  <- " + json);
        Matcher sm = Pattern.compile("\"streamUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!sm.find()) {
            System.out.println("!! no streamUrl, stop");
            return null;
        }
        String streamUrl = unescape(sm.group(1));
        System.out.println("  streamUrl = " + streamUrl);

        System.out.println("== 2. FOLLOW REDIRECTS ==");
        String real = follow(streamUrl);
        if (real != null) {
            System.out.println("== 3. REAL STREAM URL ==");
            System.out.println(real);
        }
        return real;
    }

    public String follow(String startUrl) throws IOException {
        String cur = startUrl;
        for (int hop = 1; hop <= MAX_HOPS; hop++) {
            Map<String, String> h = new LinkedHashMap<String, String>();
            h.put("User-Agent", PLAYER_UA);
            h.put("Accept-Encoding", "identity");
            String raw = httpHeaders(cur, h, viaAdb);
            String status = firstLine(raw);
            String loc = header(raw, "Location");
            String ct = header(raw, "Content-Type");
            System.out.println("  [" + hop + "] " + status + "  " + cur);
            int code = parseCode(status);
            if (loc != null && code >= 300 && code < 400) {
                System.out.println("       Location: " + loc);
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            boolean isStream = (ct != null && (ct.contains("mpegurl") || ct.contains("video/")
                    || ct.contains("octet-stream"))) || raw.toLowerCase(Locale.US).contains("#extm3u");
            if (code == 200 && isStream) {
                System.out.println("       Content-Type: " + ct + "  [REAL STREAM]");
                return cur;
            }
            System.out.println("       Content-Type: " + ct + "  (not a stream)");
            return null;
        }
        System.out.println("!! too many redirects");
        return null;
    }

    // ---------- transport ----------

    private static Map<String, String> appHeaders() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("User-Agent", APP_UA);
        h.put("x-user-id", USER_ID);
        h.put("x-app-version", APP_VERSION);
        h.put("content-type", "application/json");
        h.put("accept-encoding", "identity");
        return h;
    }

    private String httpBody(String url, Map<String, String> headers, int maxBytes, boolean adb) throws IOException {
        if (adb) return adbCurl(url, headers, false, maxBytes);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestMethod("GET");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) { c.disconnect(); return "HTTP " + code; }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0 && bo.size() < maxBytes) bo.write(buf, 0, Math.min(n, maxBytes - bo.size()));
        in.close();
        c.disconnect();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private String httpHeaders(String url, Map<String, String> headers, boolean adb) throws IOException {
        if (adb) return adbCurl(url, headers, true, 0);
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestMethod("GET");
        for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(c.getResponseCode()).append("\r\n");
        for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
            if (e.getKey() == null) continue;
            for (String v : e.getValue()) sb.append(e.getKey()).append(": ").append(v).append("\r\n");
        }
        c.disconnect();
        return sb.toString();
    }

    /** Run curl inside the phone via adb; returns response headers + optional body. */
    private String adbCurl(String url, Map<String, String> headers, boolean headersOnly, int maxBytes) throws IOException {
        StringBuilder sh = new StringBuilder("#!/system/bin/sh\n");
        sh.append("curl -sS --noproxy 127.0.0.1 --max-time 12");
        if (headersOnly) sh.append(" -D - -o /dev/null");
        sh.append(" -A \"").append(APP_UA).append("\"");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String k = e.getKey();
            if (k.equalsIgnoreCase("User-Agent")) continue;
            sh.append(" -H \"").append(k).append(": ").append(e.getValue()).append("\"");
        }
        sh.append(" \"").append(url).append("\"\n");
        File tmp = File.createTempFile("sl_", ".sh");
        FileOutputStream fo = new FileOutputStream(tmp);
        fo.write(sh.toString().getBytes(StandardCharsets.UTF_8));
        fo.close();
        try {
            String remote = "/data/local/tmp/sl_java.sh";
            run(new String[]{ADB, "push", tmp.getAbsolutePath(), remote});
            return run(new String[]{ADB, "shell", "su", "-c", "sh " + remote});
        } finally {
            tmp.delete();
        }
    }

    private static String run(String[] cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = p.getInputStream().read(buf)) > 0) bo.write(buf, 0, n);
        try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        String s = new String(bo.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        // strip adb push progress line
        if (s.contains("file pushed")) {
            int i = s.indexOf('\n');
            if (i >= 0) s = s.substring(i + 1);
        }
        return s.trim();
    }

    private static String firstLine(String raw) {
        int i = raw.indexOf('\n');
        return (i < 0 ? raw : raw.substring(0, i)).replace("\r", "").trim();
    }

    private static int parseCode(String status) {
        Matcher m = Pattern.compile("\\s(\\d{3})\\b").matcher(status);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static String header(String raw, String name) {
        Matcher m = Pattern.compile("(?im)^" + Pattern.quote(name) + ":\\s*(.+)$").matcher(raw);
        return m.find() ? m.group(1).replace("\r", "").trim() : null;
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
}
