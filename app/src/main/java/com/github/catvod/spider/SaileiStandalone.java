package com.github.catvod.spider;

import com.github.catvod.utils.ProxyVideo;
import com.github.catvod.crawler.SpiderDebug;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Standalone saileitv live source bridge: TV channels only (no app, no 48881, no local tunnel).
 *
 * Embedded 4 groups / 81 channels. Three upstream strategies, all independent of the Android app:
 *   1) 18 CCTV channels: ktemp.cnlive.club/ysp/<slug>.m3u8 -> 302 to CCTV official CDN (unsigned).
 *   2) 20 /play/ channels: direct gzstv.com HLS (unsigned).
 *   3) 43 /channel/ channels: public ktemp.cnlive.club/checkout mints a fresh signed URL
 *      on every play (x-app-token = MD5("saileitv_app_secret_" + tsMillis)), then follow 302.
 *
 * Actions:
 *   do=sailei                    -> complete grouped M3U
 *   do=saileiPlay&channelId=<id> -> resolve upstream -> follow 302 -> ProxyVideo
 *   do=saileiDiag                -> self-check (public checkout)
 *
 * All source code is ASCII (channel names use unicode escapes).
 */
public class SaileiStandalone {

    private static final String SELF_PROXY = "http://127.0.0.1:9978/proxy";
    private static final String PUBLIC_HOST = "http://ktemp.cnlive.club";
    private static final String TOKEN_SECRET = "saileitv_app_secret_";
    private static final String APP_UA = "com.saileitv/1.3.2 (1)";
    private static final String APP_VERSION = "1.3.2";
    private static final String USER_ID = "c7c7dd55-64c1-442d-b204-de5443fa8f43";
    private static final String PLAYER_UA = "ExoPlayer";
    private static final int MAX_HOPS = 10;

    // group|name|channelId|icon|upstream
    // upstream: "/ysp/..." direct 302 to CCTV CDN, "https://83dalshocjcy.gzstv.com/live/..."
    // direct HLS, or "CHECKOUT" = call public /checkout for a fresh signed URL.
    private static final String[] CHANNELS = new String[] {
        "\u592e\u89c6\u536b\u89c6|CCTV-1 \u7efc\u5408|65b36335|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV1.png|http://ktemp.cnlive.club/ysp/cctv1.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-2 \u8d22\u7ecf|65b5b8f5|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV2.png|http://ktemp.cnlive.club/ysp/cctv2.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-3 \u7efc\u827a|65b47a65|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV3.png|http://ktemp.cnlive.club/ysp/cctv3.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-4 \u4e2d\u6587\u56fd\u9645|n4a5d2858|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV4.png|http://ktemp.cnlive.club/ysp/cctv4.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-5 \u4f53\u80b2|65af9be4|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV5.png|http://ktemp.cnlive.club/ysp/cctv5.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-6 \u7535\u5f71|65b48560|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV6.png|http://ktemp.cnlive.club/ysp/cctv6.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-7 \u56fd\u9632\u519b\u4e8b|n408755f8|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV7.png|http://ktemp.cnlive.club/ysp/cctv7.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-8 \u7535\u89c6\u5267|50fdc854|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV8.png|http://ktemp.cnlive.club/ysp/cctv8.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-9 \u8bb0\u5f55|65b89b46|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV9.png|http://ktemp.cnlive.club/ysp/cctv9.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-10 \u79d1\u6559|4ee90a2f|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV10.png|http://ktemp.cnlive.club/ysp/cctv10.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-11 \u620f\u66f2|4ee69fa9|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV11.png|http://ktemp.cnlive.club/ysp/cctv11.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-12 \u793e\u4f1a\u4e0e\u6cd5|3bac7728|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV12.png|http://ktemp.cnlive.club/ysp/cctv12.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-13 \u65b0\u95fb|4ee827ef|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV13.png|http://ktemp.cnlive.club/ysp/cctv13.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-14 \u5c11\u513f|4ee72d51|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV14.png|http://ktemp.cnlive.club/ysp/cctv14.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-15 \u97f3\u4e50|4eeedf1f|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV15.png|http://ktemp.cnlive.club/ysp/cctv15.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-16 \u5965\u6797\u5339\u514b|34622605|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV16.png|http://ktemp.cnlive.club/ysp/cctv16.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-17 \u519c\u4e1a\u519c\u6751|322d3cd3|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV17.png|http://ktemp.cnlive.club/ysp/cctv17.m3u8",
        "\u592e\u89c6\u536b\u89c6|CCTV-5+ \u4f53\u80b2\u8d5b\u4e8b|nef8dac1|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CCTV5+.png|http://ktemp.cnlive.club/ysp/cctv5p.m3u8",
        "\u592e\u89c6\u536b\u89c6|\u91cd\u6e29\u7ecf\u5178|1e1c6a0d||CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u6e56\u5357\u536b\u89c6|5a53e58d|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u6e56\u5357\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u6d59\u6c5f\u536b\u89c6|5a3edab2|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u6d59\u6c5f\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u6c5f\u82cf\u536b\u89c6|5a21705c|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u6c5f\u82cf\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u4e1c\u65b9\u536b\u89c6|4bf2a9e9|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u65b9\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u5317\u4eac\u536b\u89c6|4ddfb741|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u5317\u4eac\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u6df1\u5733\u536b\u89c6|5a3478ee|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u6df1\u5733\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u5e7f\u4e1c\u536b\u89c6|530cf649|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u5e7f\u4e1c\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u4e1c\u5357\u536b\u89c6|4bada807|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u5357\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u5e7f\u897f\u536b\u89c6|53ebe4ec|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u5e7f\u897f\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u6e56\u5317\u536b\u89c6|5a52f54d|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u6e56\u5317\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|\u56db\u5ddd\u536b\u89c6|4fcef3ee|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u56db\u5ddd\u536b\u89c6.png|CHECKOUT",
        "\u592e\u89c6\u536b\u89c6|CGTN|2708082f|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/CGTN.png|CHECKOUT",
        "\u5e7f\u4e1c|\u5927\u6e7e\u533a\u536b\u89c6|684d0497|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u5927\u6e7e\u533a\u536b\u89c6.png|CHECKOUT",
        "\u5e7f\u4e1c|\u5e7f\u4e1c\u73e0\u6c5f|n6e47401d||https://83dalshocjcy.gzstv.com/live/OHxRl38IRacRHIPjTcjqIQZUoFhWj6.m3u8",
        "\u5e7f\u4e1c|\u5e7f\u4e1c\u4f53\u80b2|n2afd3461||https://83dalshocjcy.gzstv.com/live/OHxRl38IRacRHIPjTcjqIQZUoFhWj4.m3u8",
        "\u5e7f\u4e1c|\u5e7f\u4e1c\u5f71\u89c6|n2afb37ab||https://83dalshocjcy.gzstv.com/live/Chi2HYJnhUrHy9O7.m3u8",
        "\u5e7f\u4e1c|\u6c55\u5934\u7efc\u5408|n2483dc12||https://83dalshocjcy.gzstv.com/live/OHxRl38IRacRHIPjTcjqIQZUoFhWj3.m3u8",
        "\u5e7f\u4e1c|\u6c55\u5934\u7ecf\u6d4e|7e5a2477||https://83dalshocjcy.gzstv.com/live/OHxRl38IRacRHIPjTcjqIQZUoFhWj5.m3u8",
        "\u5e7f\u4e1c|\u6f6e\u5dde\u6c11\u751f|n230c08ff||CHECKOUT",
        "\u5e7f\u4e1c|\u6f6e\u5dde\u7efc\u5408|n2309dfa1||CHECKOUT",
        "\u9999\u6e2f|\u51e4\u51f0\u4e2d\u6587|n496e6eec|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u51e4\u51f0\u4e2d\u6587.png|https://83dalshocjcy.gzstv.com/live/Of4sffdsfdsafl38IRacfdjTcrggjqIfdUoFhWj4895f.m3u8",
        "\u9999\u6e2f|\u51e4\u51f0\u8d44\u8baf|n4966a4fb|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u51e4\u51f0\u8d44\u8baf.png|https://83dalshocjcy.gzstv.com/live/fds4sffdsfdsafl38IRacfdjTcrggjqIfggtgsd.m3u8",
        "\u9999\u6e2f|\u51e4\u51f0\u9999\u6e2f|n49654430|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u51e4\u51f0\u9999\u6e2f.png|CHECKOUT",
        "\u9999\u6e2f|\u7fe1\u7fe0\u53f0|n7549189d|https://raw.githubusercontent.com/wanglindl/TVlogo/main/img/TVB1.png|https://83dalshocjcy.gzstv.com/live/Of4sffdsfl38IRacfdjTcjqIfdUoFhWj4895.m3u8",
        "\u9999\u6e2f|\u7fe1\u7fe0\u53f0|3bc1aabf|https://raw.githubusercontent.com/wanglindl/TVlogo/main/img/TVB1.png|https://83dalshocjcy.gzstv.com/live/fdghjzOfdsfl38IRacfdjTcjqIfdUoFhWj3f.m3u8",
        "\u9999\u6e2f|\u660e\u73e0\u53f0|n75ab7db0|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u660e\u73e0.png|https://83dalshocjcy.gzstv.com/live/85mSbJRPRNBZV2gq.m3u8",
        "\u9999\u6e2f|\u65e0\u7ebf\u65b0\u95fb|n3fad9608|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u65e0\u7ebf\u65b0\u95fb.png|https://83dalshocjcy.gzstv.com/live/dgfredfs443lfdsinews.m3u8",
        "\u9999\u6e2f|now\u65b0\u95fb|n58d2e929||https://83dalshocjcy.gzstv.com/live/njHm0wdO9xPE8Iib.m3u8",
        "\u9999\u6e2f|TVBPLUS|6429ae4c|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/TVBPLUS.png|https://83dalshocjcy.gzstv.com/live/fArOHl98CDpZR91o.m3u8",
        "\u9999\u6e2f|ViuTV|78204936|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/VIUTV.png|https://83dalshocjcy.gzstv.com/live/5Mhq5jV3Lis0QdE0.m3u8",
        "\u9999\u6e2f|ViuTV 6|necd2834|https://raw.githubusercontent.com/wanglindl/TVlogo/main/img/viutv6.png|https://83dalshocjcy.gzstv.com/live/hxTfxq7jtPABXzc0.m3u8",
        "\u9999\u6e2f|HOY77|2ddccbbe||CHECKOUT",
        "\u9999\u6e2f|HOY78|2ddccbbf||CHECKOUT",
        "\u9999\u6e2f|RTHK31|n60f3d7c9||CHECKOUT",
        "\u9999\u6e2f|RTHK32|n60f3d7c8||CHECKOUT",
        "\u9999\u6e2f|\u6fb3\u89c6\u6fb3\u95e8|n141fea64||CHECKOUT",
        "\u9999\u6e2f|\u6fb3\u89c6\u536b\u661f|n142386e5||CHECKOUT",
        "\u9999\u6e2f|\u6fb3\u95e8\u4f53\u80b2|n13f65f98||CHECKOUT",
        "\u9999\u6e2f|\u6fb3\u95e8\u7efc\u827a|n13f09859||CHECKOUT",
        "\u9999\u6e2f|\u6fb3\u95e8\u83b2\u82b1|n13f00618||CHECKOUT",
        "\u9999\u6e2f|TVB1|n48d24c7b||CHECKOUT",
        "\u9999\u6e2f|TVBJ1|2e88c053||CHECKOUT",
        "\u9999\u6e2f|TVBe|n4c41a232|https://iptv.yang-1989.xyz/logo/TVBe.webp|CHECKOUT",
        "\u9999\u6e2f|TVB Drama|n6c90c5a2|https://iptv.yang-1989.xyz/logo/TVB%20Drama.webp|CHECKOUT",
        "\u9999\u6e2f|TVB Pearl Drama|n4b03d75c|https://iptv.yang-1989.xyz/logo/TVB%20Pearl%20Drama.webp|CHECKOUT",
        "\u53f0\u6e7e|\u4e2d\u5929\u65b0\u95fb|41d8a09d|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e2d\u5929\u65b0\u95fb.png|https://83dalshocjcy.gzstv.com/live/Frg9CgEU0mjUT7ts.m3u8",
        "\u53f0\u6e7e|\u5bf0\u5b87\u65b0\u95fb\u53f0|n43c34be8|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u5bf0\u5b87\u65b0\u95fb\u53f0\u6e7e.png|https://83dalshocjcy.gzstv.com/live/GNVYtjebjaTaOVpA.m3u8",
        "\u53f0\u6e7e|\u4e1c\u68ee\u65b0\u95fb\u53f0|n88aa83|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u68ee\u65b0\u95fb.png|https://83dalshocjcy.gzstv.com/live/0rc46xZKce01EJKJ.m3u8",
        "\u53f0\u6e7e|\u4e1c\u68ee\u7535\u5f71\u53f0|n5502f4|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u68ee\u7535\u5f71.png|CHECKOUT",
        "\u53f0\u6e7e|\u4e1c\u68ee\u6d0b\u7247\u53f0|n7160b4|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u68ee\u6d0b\u7247.png|CHECKOUT",
        "\u53f0\u6e7e|\u4e1c\u68ee\u5e7c\u5e7c\u53f0|naa6d18|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u4e1c\u68ee\u5e7c\u5e7c.png|CHECKOUT",
        "\u53f0\u6e7e|TVBS HD|154f9d73|https://raw.githubusercontent.com/wanglindl/TVlogo/main/img/TVBS.png|https://83dalshocjcy.gzstv.com/live/PrEaxD0ltpUGKj6W.m3u8",
        "\u53f0\u6e7e|TVBS \u65b0\u95fb\u53f0|n69ccce92|https://raw.githubusercontent.com/wanglindl/TVlogo/main/img/TVBS1.png|https://83dalshocjcy.gzstv.com/live/Zo88QGAIEdlTCnD0.m3u8",
        "\u53f0\u6e7e|\u7eac\u6765\u4f53\u80b2|5816d06e|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u7eac\u6765\u4f53\u80b2.png|CHECKOUT",
        "\u53f0\u6e7e|\u7eac\u6765\u7535\u5f71|581b458b|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u7eac\u6765\u7535\u5f71.png|CHECKOUT",
        "\u53f0\u6e7e|\u9f99\u534e\u620f\u5267|66c51883|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u9f99\u534e\u620f\u5267.png|CHECKOUT",
        "\u53f0\u6e7e|\u9f99\u534e\u5076\u50cf|66c2f564|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u9f99\u534e\u5076\u50cf.png|CHECKOUT",
        "\u53f0\u6e7e|\u9f99\u534e\u7535\u5f71|66c77727|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u9f99\u534e\u7535\u5f71.png|CHECKOUT",
        "\u53f0\u6e7e|\u9f99\u534e\u6d0b\u7247|66c68ce7|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u9f99\u534e\u6d0b\u7247.png|CHECKOUT",
        "\u53f0\u6e7e|\u9f99\u534e\u7ecf\u5178|66c892d4|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u9f99\u534e\u7ecf\u5178.png|CHECKOUT",
        "\u53f0\u6e7e|\u597d\u840a\u5862\u96fb\u5f71\u53f0|n2db95de5|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u597d\u83b1\u575e\u7535\u5f71.png|CHECKOUT",
        "\u53f0\u6e7e|\u7f8e\u4e9a\u7535\u5f71|5824ef5e|https://gcore.jsdelivr.net/gh/taksssss/tv/icon/\u7f8e\u4e9a\u7535\u5f71.png|CHECKOUT"
    };

    public static Object[] proxy(Map<String, String> params) {
        String action = params.get("do");
        if ("sailei".equals(action)) {
            return new Object[]{200, "text/plain; charset=utf-8",
                    new ByteArrayInputStream(getM3u().getBytes(StandardCharsets.UTF_8))};
        }
        if ("saileiPlay".equals(action)) {
            String cid = params.get("channelId");
            if (cid == null || cid.trim().isEmpty()) return err(400, "Missing channelId");
            String real = resolve(cid.trim());
            if (real == null) return err(502, "Cannot resolve stream for " + cid);
            SpiderDebug.log("[sailei] " + cid + " -> " + real);
            try {
                Map<String, String> h = new HashMap<String, String>();
                h.put("User-Agent", PLAYER_UA);
                return ProxyVideo.proxy(real, h);
            } catch (Exception e) {
                SpiderDebug.log("[sailei] ProxyVideo failed: " + e.getMessage());
                return err(502, "proxy stream failed: " + e.getMessage());
            }
        }
        if ("saileiDiag".equals(action)) {
            String probe;
            try {
                probe = checkout("5a53e58d");
            } catch (Exception e) {
                probe = null;
            }
            return err(200, "standalone ok, " + CHANNELS.length
                    + " channels, public checkout=" + (probe == null ? "FAIL" : "OK"));
        }
        return err(400, "Unknown sailei action");
    }

    public static String getM3u() {
        StringBuilder sb = new StringBuilder("#EXTM3U\n");
        for (String row : CHANNELS) {
            String[] f = row.split("\\|", -1);
            sb.append("#EXTINF:-1 tvg-id=\"").append(f[2]).append("\" tvg-logo=\"")
              .append(f[3]).append("\" group-title=\"").append(f[0])
              .append("\",").append(f[1]).append("\n");
            sb.append(SELF_PROXY).append("?do=saileiPlay&channelId=").append(f[2]).append("\n");
        }
        return sb.toString();
    }

    /** Resolve to the final CDN URL; never touches 48881 or any app. */
    public static String resolve(String channelId) {
        for (String row : CHANNELS) {
            String[] f = row.split("\\|", -1);
            if (f[2].equals(channelId)) {
                try {
                    boolean dynamic = "CHECKOUT".equals(f[4]);
                    String start = dynamic ? checkout(channelId) : f[4];
                    if (start == null && dynamic) start = checkout(channelId);
                    if (start == null) return null;
                    // gzstv.com CDN intermittently returns 404 on healthy streams; retry briefly.
                    int tries = dynamic ? 2 : 4;
                    for (int i = 0; i < tries; i++) {
                        String finalUrl = follow(start);
                        if (finalUrl != null) return finalUrl;
                        if (i + 1 < tries) Thread.sleep(500);
                    }
                    // Fallback: try public checkout once for direct sources that fail
                    if (!dynamic) {
                        String alt = checkout(channelId);
                        return alt == null ? null : follow(alt);
                    }
                    return null;
                } catch (Exception e) {
                    SpiderDebug.log("[sailei] resolve failed " + channelId + ": " + e.getMessage());
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Call the public ktemp Express /checkout to mint a fresh signed URL.
     * The server returns an address with host 127.0.0.1:48881; point it at the public host.
     */
    private static String checkout(String channelId) throws Exception {
        long ts = System.currentTimeMillis();
        String token = md5(TOKEN_SECRET + ts);
        HttpURLConnection c = (HttpURLConnection) new URL(PUBLIC_HOST
                + "/checkout?channelId=" + channelId).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", APP_UA);
        c.setRequestProperty("x-app-token", token);
        c.setRequestProperty("x-timestamp", String.valueOf(ts));
        c.setRequestProperty("x-user-id", USER_ID);
        c.setRequestProperty("x-app-version", APP_VERSION);
        try {
            int code = c.getResponseCode();
            if (code != 200) {
                SpiderDebug.log("[sailei] checkout " + channelId + " code=" + code);
                return null;
            }
            String body = readAll(c.getInputStream());
            int i = body.indexOf("\"streamUrl\"");
            if (i < 0) return null;
            i = body.indexOf('"', i + 11);
            int j = body.indexOf('"', i + 1);
            if (i < 0 || j < 0) return null;
            String url = body.substring(i + 1, j).replace("\\/", "/");
            return url.replace("http://127.0.0.1:48881", PUBLIC_HOST);
        } finally {
            c.disconnect();
        }
    }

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
                    || ct.toLowerCase(Locale.US).contains("octet-stream")
                    || ct.toLowerCase(Locale.US).contains("text/plain"));
            if (code == 200 && isStream) {
                c.disconnect();
                return cur;
            }
            c.disconnect();
            SpiderDebug.log("[sailei] follow stop hop=" + hop + " code=" + code + " ct=" + ct + " url=" + cur);
            return null;
        }
        return null;
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String md5(String s) throws Exception {
        byte[] b = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            out[i * 2] = hex[(b[i] >> 4) & 15];
            out[i * 2 + 1] = hex[b[i] & 15];
        }
        return new String(out);
    }

    private static Object[] err(int code, String msg) {
        return new Object[]{code, "text/plain; charset=utf-8",
                new ByteArrayInputStream(msg.getBytes(StandardCharsets.UTF_8))};
    }
}
