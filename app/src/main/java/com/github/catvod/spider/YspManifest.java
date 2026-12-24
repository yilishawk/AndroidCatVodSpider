package com.github.catvod.spider;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 匿名清单处理，移植自 ysp 的 YspManifest.kt：
 * 同序号地址 pin（同名同主机保留旧地址）+ 滚动历史 extend（20s/4~10 片、
 * 慢节点容忍、断档桥接、targetDuration 水印、EXT-X-START 注入）。
 * 认不出的清单原样返回。
 */
class YspManifest {

    private static final double HISTORY_SECONDS = 20.0;
    private static final int HISTORY_MIN_SEGMENTS = 4;
    private static final int HISTORY_MAX_SEGMENTS = 10;
    private static final long HISTORY_IDLE_MS = 30_000L;
    private static final int LAG_TOLERANCE = 10;
    private static final int GAP_BRIDGE_MAX = 6;
    private static final int PIN_MARGIN = 30;

    private final Map<Long, String> pins = new HashMap<>();
    private final TreeMap<Long, Segment> entries = new TreeMap<>();
    private String identity;
    private long tail = Long.MIN_VALUE;
    private long lastExtendAt;
    private int targetWatermark;
    double coveredSeconds;

    private static class Segment {
        long seq;
        List<String> tags;
        String url;
        double duration;
    }

    private static class Parsed {
        List<String> header;
        List<Segment> segments;
        long firstSeq;
        long kept;
        long last;
        int targetDuration;
        String identity;
    }

    synchronized String process(String text, String baseUrl, long now) {
        String pinned = pin(text, baseUrl);
        return extend(pinned, now);
    }

    // ---------- pin ----------

    private String pin(String text, String baseUrl) {
        String[] lines = text.replace("\r", "").split("\n", -1);
        long firstSeq = 0;
        for (String line : lines) {
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                try {
                    firstSeq = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                } catch (Exception ignored) {
                }
            }
        }
        String baseHost = hostOf(baseUrl);
        StringBuilder out = new StringBuilder();
        long seq = firstSeq;
        long lastSeq = firstSeq - 1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() || line.startsWith("#")) {
                out.append(line);
            } else {
                String absolute = resolve(baseUrl, line.trim());
                String old = pins.get(seq);
                String chosen = absolute;
                if (old != null && fileName(old).equals(fileName(absolute)) && hostOf(old) != null && hostOf(old).equals(baseHost)) {
                    chosen = old;
                } else {
                    pins.put(seq, absolute);
                }
                out.append(chosen);
                lastSeq = seq;
                seq++;
            }
            if (i < lines.length - 1) out.append("\n");
        }
        Iterator<Long> it = pins.keySet().iterator();
        while (it.hasNext()) {
            long key = it.next();
            if (key < firstSeq - PIN_MARGIN || key >= lastSeq + 1 + PIN_MARGIN) it.remove();
        }
        return out.toString();
    }

    // ---------- extend ----------

    private String extend(String text, long now) {
        Parsed parsed = parse(text);
        if (parsed == null) {
            reset();
            coveredSeconds = 0;
            return text;
        }
        long rawEnd = parsed.segments.isEmpty() ? parsed.firstSeq - 1
                : parsed.segments.get(parsed.segments.size() - 1).seq;
        boolean continuous = parsed.identity.equals(identity) && tail != Long.MIN_VALUE
                && now - lastExtendAt <= HISTORY_IDLE_MS;
        boolean lagging = continuous && rawEnd < tail && tail - rawEnd <= LAG_TOLERANCE;
        if (!continuous || (rawEnd < tail && !lagging)) {
            entries.clear();
            tail = Long.MIN_VALUE;
            targetWatermark = 0;
            lagging = false;
            continuous = false;
        }
        identity = parsed.identity;
        lastExtendAt = now;

        if (lagging) {
            for (Segment seg : parsed.segments) {
                if (!entries.containsKey(seg.seq)) entries.put(seg.seq, seg);
            }
        } else {
            // 断档桥接
            if (continuous && tail != Long.MIN_VALUE && parsed.firstSeq > tail + 1
                    && parsed.firstSeq - tail - 1 <= GAP_BRIDGE_MAX && !parsed.segments.isEmpty()) {
                Segment first = parsed.segments.get(0);
                for (long m = tail + 1; m < parsed.firstSeq; m++) {
                    if (m < parsed.kept || entries.containsKey(m)) continue;
                    String url = first.url.replaceFirst("-" + parsed.firstSeq + "\\.ts", "-" + m + ".ts");
                    if (url.equals(first.url)) continue;
                    Segment bridged = new Segment();
                    bridged.seq = m;
                    bridged.tags = new ArrayList<>(first.tags);
                    bridged.url = url;
                    bridged.duration = first.duration;
                    entries.put(m, bridged);
                }
            }
            for (Segment seg : parsed.segments) {
                Segment old = entries.get(seg.seq);
                if (old == null) {
                    entries.put(seg.seq, seg);
                } else if (!String.valueOf(hostOf(old.url)).equals(String.valueOf(hostOf(seg.url)))) {
                    entries.put(seg.seq, seg);
                }
            }
            Iterator<Long> it = entries.keySet().iterator();
            while (it.hasNext()) {
                long key = it.next();
                if (key < parsed.kept || key > rawEnd) it.remove();
            }
            tail = rawEnd;
        }

        // 窗口选取：从最大 seq 向前连续取
        List<Segment> window = new ArrayList<>();
        double seconds = 0;
        if (!entries.isEmpty()) {
            long expect = entries.lastKey();
            List<Segment> reversed = new ArrayList<>();
            while (entries.containsKey(expect) && reversed.size() < HISTORY_MAX_SEGMENTS) {
                Segment seg = entries.get(expect);
                reversed.add(seg);
                seconds += seg.duration;
                expect--;
                if (seconds >= HISTORY_SECONDS
                        && reversed.size() >= Math.max(HISTORY_MIN_SEGMENTS, parsed.segments.size())) break;
            }
            for (int i = reversed.size() - 1; i >= 0; i--) window.add(reversed.get(i));
        }
        coveredSeconds = seconds;
        double maxDuration = 0;
        for (Segment seg : window) maxDuration = Math.max(maxDuration, seg.duration);
        targetWatermark = Math.max(targetWatermark,
                Math.max(parsed.targetDuration, (int) Math.ceil(maxDuration)));

        // 窗口外旧条目删除
        if (!window.isEmpty()) {
            long windowFirst = window.get(0).seq;
            Iterator<Long> it = entries.keySet().iterator();
            while (it.hasNext()) if (it.next() < windowFirst) it.remove();
        }

        if (!lagging && window.size() == parsed.segments.size()
                && targetWatermark == parsed.targetDuration) {
            return text;
        }
        if (window.isEmpty()) return text;

        StringBuilder out = new StringBuilder();
        for (String line : parsed.header) {
            if (line.startsWith("#EXT-X-START:")) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                out.append("#EXT-X-MEDIA-SEQUENCE:").append(window.get(0).seq).append("\n");
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                out.append("#EXT-X-TARGETDURATION:").append(targetWatermark).append("\n");
            } else {
                out.append(line).append("\n");
            }
        }
        out.append(String.format(java.util.Locale.US, "#EXT-X-START:TIME-OFFSET=-%.3f,PRECISE=NO\n",
                Math.min(HISTORY_SECONDS, seconds)));
        for (Segment seg : window) {
            for (String tag : seg.tags) out.append(tag).append("\n");
            out.append(seg.url).append("\n");
        }
        return out.toString();
    }

    private Parsed parse(String text) {
        String[] lines = text.replace("\r", "").split("\n");
        Parsed parsed = new Parsed();
        parsed.header = new ArrayList<>();
        parsed.segments = new ArrayList<>();
        parsed.kept = Long.MIN_VALUE;
        parsed.last = Long.MAX_VALUE;
        boolean hasSequence = false;
        boolean segmentsStarted = false;
        List<String> pendingTags = new ArrayList<>();
        Double pendingDuration = null;
        Pattern rangePattern = Pattern.compile("#EXT-QQHLS-SEGMENT_RANGE:(\\d+)-(\\d+)");
        Pattern seqPattern = Pattern.compile("-(\\d+)\\.ts$");

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-")) {
                boolean supported = line.startsWith("#EXT-X-VERSION:")
                        || line.startsWith("#EXT-X-MEDIA-SEQUENCE:")
                        || line.startsWith("#EXT-X-TARGETDURATION:")
                        || line.startsWith("#EXT-X-ALLOW-CACHE:")
                        || line.equals("#EXT-X-INDEPENDENT-SEGMENTS")
                        || line.startsWith("#EXT-X-START:")
                        || line.startsWith("#EXT-X-PROGRAM-DATE-TIME:");
                if (!supported) return null;
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    try {
                        parsed.firstSeq = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim());
                        hasSequence = true;
                    } catch (Exception e) {
                        return null;
                    }
                }
                if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    try {
                        parsed.targetDuration = Integer.parseInt(line.substring("#EXT-X-TARGETDURATION:".length()).trim());
                    } catch (Exception ignored) {
                    }
                }
                if (!segmentsStarted && !line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                    parsed.header.add(line);
                    continue;
                }
                if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                    pendingTags.add(line);
                    continue;
                }
                return null;
            }
            Matcher rangeMatcher = rangePattern.matcher(line);
            if (rangeMatcher.matches()) {
                parsed.kept = Long.parseLong(rangeMatcher.group(1));
                parsed.last = Long.parseLong(rangeMatcher.group(2));
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                segmentsStarted = true;
                try {
                    String dur = line.substring("#EXTINF:".length()).split(",")[0].trim();
                    pendingDuration = Double.parseDouble(dur);
                } catch (Exception e) {
                    return null;
                }
                pendingTags.add(line);
                continue;
            }
            if (line.startsWith("#EXT-QQHLS-MACHINEID") || line.startsWith("#EXT-QQHLS-START-TIME")
                    || line.startsWith("#EXT-SID")) {
                segmentsStarted = true;
                pendingTags.add(line);
                continue;
            }
            if (line.startsWith("#")) {
                if (!segmentsStarted) {
                    parsed.header.add(line);
                    continue;
                }
                return null;
            }
            // URL 行
            segmentsStarted = true;
            if (pendingDuration == null || pendingDuration <= 0 || pendingDuration > 15) return null;
            long seq = parsed.firstSeq + parsed.segments.size();
            String name = fileName(line);
            Matcher seqMatcher = seqPattern.matcher(name);
            if (!seqMatcher.find() || Long.parseLong(seqMatcher.group(1)) != seq) return null;
            Segment seg = new Segment();
            seg.seq = seq;
            seg.tags = new ArrayList<>(pendingTags);
            seg.url = line;
            seg.duration = pendingDuration;
            parsed.segments.add(seg);
            pendingTags.clear();
            pendingDuration = null;
        }
        if (!hasSequence || !pendingTags.isEmpty() || parsed.segments.isEmpty()) return null;
        if (parsed.kept == Long.MIN_VALUE) parsed.kept = parsed.firstSeq - 10;
        long rawEnd = parsed.segments.get(parsed.segments.size() - 1).seq;
        if (parsed.kept > parsed.firstSeq || parsed.last < rawEnd) return null;
        String firstName = fileName(parsed.segments.get(0).url);
        parsed.identity = firstName.replaceFirst("-\\d+\\.ts$", "");
        return parsed;
    }

    private void reset() {
        pins.clear();
        entries.clear();
        identity = null;
        tail = Long.MIN_VALUE;
        targetWatermark = 0;
    }

    static String resolve(String base, String ref) {
        try {
            return new URI(base).resolve(ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    static String fileName(String url) {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    static String hostOf(String url) {
        try {
            return new URI(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }
}
