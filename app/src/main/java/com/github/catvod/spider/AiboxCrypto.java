package com.github.catvod.spider;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * aibox.eu.org(臻享视听) -> gta6_api 实时解析。
 * 仅使用 Android API 23 可用的 JCE API:EC/ECDH/HmacSHA256/AES-GCM。
 * 不使用 java.util.Base64(API 26),自带 base64url 实现; 零第三方依赖。
 *
 * 协议(静态逆向 + 实测确认):
 *   1. 生成 ECDH P-256 密钥对, 公钥(65B 非压缩点) b64url 放进 accept 头
 *   2. 请求头强制 Origin: https://aibox.eu.org(无尾斜杠)
 *   3. 响应: [0]=ver, [1..65]=服务端P-256公钥, [66..77]=GCM IV(12B), [78..]=密文+tag
 *      ECDH -> HKDF-SHA256(salt=空, info="SoPlayer response v1") -> AES-GCM-256
 *      aad = payload[0..78]
 *
 * 线路策略(官方 A 优先, cz 无签名源兜底):
 *   A. POST /public/resolve {page_url} -> svip.tyghyj.com 带 auth_key 的入口;
 *      由本类在同一出口跟完 302, 返回无签名的 _@coffee_edge_bot.m3u8?free=1,
 *      并校验 body 为 #EXTM3U。规避 auth_key 绑定出口 IP 导致的真机 404。
 *   B. 若 A 失败: GET /public/catalog/choices?url= -> 找 cz 候选 id(cz:<n>)
 *      -> GET /public/catalog/open?id= -> 站内虚拟页
 *      -> POST /public/resolve {page_url:虚拟页} -> svip11.czzyplay.com 无签名 m3u8
 *      该链路不含 auth_key / 302 / 伪装 MIME, 同样校验 #EXTM3U。
 *   C. 两层都失败才回退 A 的原始入口 URL, 保持原有行为不倒退。
 */
public class AiboxCrypto {

    private static final String BASE = "https://rock-star-gta6-v1.aibox.eu.org/gta6_api";
    private static final String CONTENT_TYPE = "application/vnd.soplayer.v1";
    private static final String HKDF_INFO = "SoPlayer response v1";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    // secp256r1 X.509 SubjectPublicKeyInfo 固定 DER 前缀(23B)
    private static final byte[] SPKI_PREFIX = new byte[]{
            (byte) 0x30, 0x59, 0x30, 0x13,
            0x06, 0x07, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x02, 0x01,
            0x06, 0x08, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x03, 0x01, 0x07,
            0x03, 0x42, 0x00
    };

    private static void log(String s) {
        System.err.println("[AiboxCrypto] " + s);
    }

    // ==================== base64url (API 23 兼容) ====================
    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    private static String b64url(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0, n = data.length;
        while (i + 3 <= n) {
            int v = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8) | (data[i + 2] & 0xFF);
            sb.append(B64[(v >> 18) & 63]).append(B64[(v >> 12) & 63])
              .append(B64[(v >> 6) & 63]).append(B64[v & 63]);
            i += 3;
        }
        int rem = n - i;
        if (rem == 1) {
            int v = (data[i] & 0xFF) << 16;
            sb.append(B64[(v >> 18) & 63]).append(B64[(v >> 12) & 63]);
        } else if (rem == 2) {
            int v = ((data[i] & 0xFF) << 16) | ((data[i + 1] & 0xFF) << 8);
            sb.append(B64[(v >> 18) & 63]).append(B64[(v >> 12) & 63]).append(B64[(v >> 6) & 63]);
        }
        return sb.toString();
    }

    // ==================== HKDF-SHA256 (salt 为空, 只需 1 块 32B) ====================
    private static byte[] hkdf32(byte[] ikm, byte[] info) throws Exception {
        byte[] salt = new byte[32]; // RFC5869: salt 为空等价于 32 个 0x00
        Mac extract = Mac.getInstance("HmacSHA256");
        extract.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = extract.doFinal(ikm);

        Mac expand = Mac.getInstance("HmacSHA256");
        expand.init(new SecretKeySpec(prk, "HmacSHA256"));
        expand.update(info);
        expand.update((byte) 0x01);
        return expand.doFinal();
    }

    /** 把 65B 非压缩 EC 点包装成 X.509 SubjectPublicKeyInfo */
    private static byte[] wrapSpki(byte[] point) {
        if (point.length != 65 || point[0] != 0x04) {
            throw new IllegalArgumentException("不是 P-256 非压缩公钥点");
        }
        byte[] out = new byte[SPKI_PREFIX.length + point.length];
        System.arraycopy(SPKI_PREFIX, 0, out, 0, SPKI_PREFIX.length);
        System.arraycopy(point, 0, out, SPKI_PREFIX.length, point.length);
        return out;
    }

    /** 解一个响应体;失败返回 null */
    private static JSONObject open(KeyPair pair, byte[] payload) {
        try {
            if (payload.length < 79) return null;
            byte[] srvPoint = Arrays.copyOfRange(payload, 1, 66);
            byte[] iv = Arrays.copyOfRange(payload, 66, 78);
            byte[] ct = Arrays.copyOfRange(payload, 78, payload.length);

            KeyFactory kf = KeyFactory.getInstance("EC");
            java.security.PublicKey srvPub = kf.generatePublic(new X509EncodedKeySpec(wrapSpki(srvPoint)));

            KeyAgreement ka = KeyAgreement.getInstance("ECDH");
            ka.init(pair.getPrivate());
            ka.doPhase(srvPub, true);
            byte[] shared = ka.generateSecret();

            byte[] aesKey = hkdf32(shared, HKDF_INFO.getBytes(StandardCharsets.UTF_8));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv));
            c.updateAAD(Arrays.copyOfRange(payload, 0, 78));
            byte[] plain = c.doFinal(ct);
            // 部分响应(如 /public/catalog/choices、/public/config)明文为 gzip
            if (plain.length > 2 && (plain[0] & 0xFF) == 0x1f && (plain[1] & 0xFF) == 0x8b) {
                java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(
                        new java.io.ByteArrayInputStream(plain));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] gb = new byte[4096];
                int gn;
                while ((gn = gz.read(gb)) > 0) bos.write(gb, 0, gn);
                gz.close();
                plain = bos.toByteArray();
            }
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 手写 HTTPS (API 23 兼容) ====================
    private static class HttpReply {
        int status = -1;
        String headers = "";
        byte[] body = new byte[0];
    }

    /** 解 chunked 传输编码 */
    private static byte[] unchunk(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int p = 0;
        while (p < raw.length) {
            int eol = p;
            while (eol < raw.length && !(raw[eol] == '\r' && eol + 1 < raw.length && raw[eol + 1] == '\n')) eol++;
            if (eol + 1 >= raw.length) break;
            String line = new String(raw, p, eol - p, StandardCharsets.US_ASCII).trim();
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            int size;
            try { size = Integer.parseInt(line.trim(), 16); } catch (Exception e) { break; }
            p = eol + 2;
            if (size == 0) break;
            if (p + size > raw.length) break;
            out.write(raw, p, size);
            p += size + 2; // 跳过块尾 CRLF
        }
        return out.toByteArray();
    }

    /**
     * 手写 HTTPS 请求。不用 HttpURLConnection: JDK 会把 Origin 当受限头吞掉,
     * 而 gta6_api 强制校验 Origin: https://aibox.eu.org, 缺了就 403 code=origin。
     * accept 为空时不带加密头, 用于直接 GET m3u8(模拟播放器裸请求)。
     */
    private static HttpReply request(String url, String method, String body, String accept) throws Exception {
        URL u = new URL(url);
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : 443;
        String path = u.getPath() + (u.getQuery() == null ? "" : ("?" + u.getQuery()));

        javax.net.ssl.SSLSocket sock = (javax.net.ssl.SSLSocket)
                javax.net.ssl.SSLSocketFactory.getDefault().createSocket(host, port);
        sock.setSoTimeout(20000);
        try {
            byte[] reqBody = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append("\r\n");
            req.append("User-Agent: ").append(UA).append("\r\n");
            if (body != null) req.append("Content-Type: application/json\r\n");
            if (accept != null) req.append("accept: ").append(accept).append("\r\n");
            if (url.startsWith(BASE)) {
                req.append("Origin: https://aibox.eu.org\r\n");
                req.append("Referer: https://aibox.eu.org/\r\n");
            }
            req.append("Content-Length: ").append(reqBody.length).append("\r\n");
            req.append("Connection: close\r\n\r\n");
            OutputStream os = sock.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.US_ASCII));
            os.write(reqBody);
            os.flush();

            InputStream is = sock.getInputStream();
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) raw.write(buf, 0, n);
            byte[] all = raw.toByteArray();

            HttpReply rep = new HttpReply();
            int sep = -1;
            for (int i = 0; i + 3 < all.length; i++) {
                if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
                    sep = i + 4;
                    break;
                }
            }
            if (sep < 0) return rep;
            rep.headers = new String(all, 0, sep, StandardCharsets.ISO_8859_1);
            String[] lines = rep.headers.split("\r\n");
            if (lines.length > 0) {
                String[] st = lines[0].split(" ");
                if (st.length >= 2) try { rep.status = Integer.parseInt(st[1]); } catch (Exception ignored) {}
            }
            int len = -1;
            boolean chunked = false;
            for (String line : lines) {
                String low = line.toLowerCase(Locale.ROOT);
                if (low.startsWith("content-length:")) {
                    try { len = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()); } catch (Exception ignored) {}
                } else if (low.startsWith("transfer-encoding:") && low.contains("chunked")) {
                    chunked = true;
                }
            }
            byte[] payload = Arrays.copyOfRange(all, sep, all.length);
            if (chunked) rep.body = unchunk(payload);
            else if (len >= 0 && len <= payload.length) rep.body = Arrays.copyOfRange(payload, 0, len);
            else rep.body = payload;
            return rep;
        } finally {
            sock.close();
        }
    }

    /** 调 gta6_api 并解密 JSON; 失败返回 null */
    private static JSONObject apiJson(KeyPair pair, String accept, String path, String body) {
        try {
            byte[] resp = request(BASE + path, body == null ? "GET" : "POST", body, accept).body;
            return open(pair, resp);
        } catch (Exception e) {
            return null;
        }
    }

    private static String jsonBody(String pageUrl) {
        return "{\"page_url\":\"" + pageUrl.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
    }

    private static String headerValue(HttpReply rep, String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        for (String line : rep.headers.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return line.substring(line.indexOf(':') + 1).trim();
            }
        }
        return "";
    }

    /** 校验 URL 真能返回 m3u8 文本(只看 body 的 #EXTM3U, 不信任伪装的 content-type) */
    private static boolean verifyM3u8(String url) {
        try {
            HttpReply rep = request(url, "GET", null, null);
            if (rep.status != 200) return false;
            byte[] b = rep.body;
            int p = 0;
            while (p < b.length && (b[p] == ' ' || b[p] == '\n' || b[p] == '\r' || (b[p] & 0xFF) == 0xEF)) p++;
            return new String(b, p, Math.min(16, b.length - p), StandardCharsets.US_ASCII).startsWith("#EXTM3U");
        } catch (Exception e) {
            return false;
        }
    }

    private static class ResolveResult {
        String raw = "";     // 官方 A 入口(带 auth_key)
        String finalUrl = ""; // 跟完 302 且校验通过的无签名地址
    }

    /** 官方 A: POST /public/resolve -> followRedirect -> verifyM3u8 */
    private static ResolveResult resolveOfficial(KeyPair pair, String accept, String pageUrl) {
        ResolveResult r = new ResolveResult();
        JSONObject o = apiJson(pair, accept, "/public/resolve", jsonBody(pageUrl));
        if (o == null) return r;
        JSONObject line = o.optJSONObject("line");
        if (line == null) return r;
        String url = line.optString("url", "");
        if ("null".equals(url) || url.isEmpty()) return r;
        r.raw = url;
        try {
            HttpReply rep = request(url, "GET", null, null);
            if (rep.status == 302 || rep.status == 301 || rep.status == 307) {
                String loc = headerValue(rep, "Location");
                if (loc.startsWith("http") && verifyM3u8(loc)) {
                    r.finalUrl = loc;
                    return r;
                }
            } else if (rep.status == 200 && verifyM3u8(url)) {
                r.finalUrl = url;
                return r;
            }
        } catch (Exception ignored) {}
        return r;
    }

    /** cz 备用源: choices -> catalog/open -> resolve -> verifyM3u8, 全程无 auth_key/302 */
    private static String resolveCz(KeyPair pair, String accept, String pageUrl) {
      try {
        JSONObject ch = apiJson(pair, accept,
                "/public/catalog/choices?url=" + URLEncoder.encode(pageUrl, "UTF-8"), null);
        if (ch == null) return "";
        JSONArray sources = ch.optJSONArray("sources");
        if (sources == null) return "";
        String czId = "";
        for (int i = 0; i < sources.length() && czId.isEmpty(); i++) {
            JSONObject src = sources.optJSONObject(i);
            if (src == null || !"cz".equals(src.optString("id"))) continue;
            JSONArray cands = src.optJSONArray("candidates");
            if (cands == null) continue;
            for (int j = 0; j < cands.length(); j++) {
                JSONObject cand = cands.optJSONObject(j);
                if (cand == null) continue;
                JSONObject work = cand.optJSONObject("work");
                String id = work == null ? "" : work.optString("id", "");
                if (id.startsWith("cz:")) { czId = id; break; }
            }
        }
        if (czId.isEmpty()) return "";

        JSONObject op = apiJson(pair, accept,
                "/public/catalog/open?id=" + URLEncoder.encode(czId, "UTF-8"), null);
        if (op == null) return "";
        String virtual = op.optString("page_url", "");
        if (!virtual.startsWith("http")) return "";

        JSONObject rs = apiJson(pair, accept, "/public/resolve", jsonBody(virtual));
        if (rs == null) return "";
        JSONObject line = rs.optJSONObject("line");
        String url = line == null ? "" : line.optString("url", "");
        if ("null".equals(url) || url.isEmpty() || !verifyM3u8(url)) return "";
        return url;
      } catch (Exception e) {
        log("cz 异常 " + e);
        return "";
      }
    }

    /**
     * 实时解析播放页, 返回可直接播放的 m3u8 地址; 失败返回 ""。
     * 每次调用现生成 ECDH 密钥对, 不复用旧签名。
     * 策略: 官方 A(跟 302 + 校验) 优先 -> cz 无签名源兜底 -> 回退官方 A 原入口。
     */
    public static String resolve(String pageUrl) {
        if (pageUrl == null || !pageUrl.startsWith("http")) return "";
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = kpg.generateKeyPair();

            byte[] pub = pair.getPublic().getEncoded(); // X.509 SPKI, 末尾 65B 是点
            byte[] point = Arrays.copyOfRange(pub, pub.length - 65, pub.length);
            String accept = CONTENT_TYPE + ";key=" + b64url(point);

            ResolveResult off = resolveOfficial(pair, accept, pageUrl);
            if (!off.finalUrl.isEmpty()) {
                log("官方A 无签名地址 " + off.finalUrl);
                return off.finalUrl;
            }
            log("官方A 不可用 (raw=" + (off.raw.isEmpty() ? "无" : "有") + "), 尝试 cz 备用源");
            String cz = resolveCz(pair, accept, pageUrl);
            if (!cz.isEmpty()) {
                log("cz 备用源 " + cz);
                return cz;
            }
            log("cz 备用源不可用, 回退官方A 原入口");
            return off.raw;
        } catch (Exception e) {
            log("异常 " + e);
            return "";
        }
    }

    /** 命令行自测: java AiboxCrypto <page_url> */
    public static void main(String[] args) {
        String u = args.length > 0 ? args[0]
                : "https://v.qq.com/x/cover/mzc00200s9ceadt/i41036hb8od.html";
        System.out.println("input : " + u);
        System.out.println("result: " + resolve(u));
    }
}
