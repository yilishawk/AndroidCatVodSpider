package com.github.catvod.spider;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * aibox.eu.org(臻享视听) -> gta6_api 实时签名解析。
 * 仅使用 Android API 23 可用的 JCE API:EC/ECDH/HmacSHA256/AES-GCM。
 * 不使用 java.util.Base64(API 26),自带 base64url 实现。
 *
 * 协议(静态逆向 + 实测确认):
 *   1. 生成 ECDH P-256 密钥对, 公钥(65B 非压缩点) b64url 放进 accept 头
 *   2. POST https://rock-star-gta6-v1.aibox.eu.org/gta6_api/public/resolve
 *      Content-Type: application/json, Origin: https://aibox.eu.org
 *      body: {"page_url":"<播放页URL>"}
 *   3. 响应: [0]=ver, [1..65]=服务端P-256公钥, [66..77]=GCM IV(12B), [78..]=密文+tag
 *      ECDH -> HKDF-SHA256(salt=空, info="SoPlayer response v1") -> AES-GCM-256
 *      aad = payload[0..78]
 *   4. 明文 JSON 中 line.url 即带当次有效签名的 m3u8。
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
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 手写 HTTPS POST。
     * 不用 HttpURLConnection:JDK 会把 Origin 当受限头吞掉,而服务端强制校验
     * Origin: https://aibox.eu.org(无尾斜杠),缺了就 403 code=origin。
     * SSLSocket 零第三方依赖,Android API 23 完全可用。
     */
    private static byte[] requestBytes(String url, String method, String body, String accept) throws Exception {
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
            req.append("Content-Type: application/json\r\n");
            if (accept != null) req.append("accept: ").append(accept).append("\r\n");
            req.append("Origin: https://aibox.eu.org\r\n");
            req.append("Referer: https://aibox.eu.org/\r\n");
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

            // 分离 HTTP 头与 body
            int sep = -1;
            for (int i = 0; i + 3 < all.length; i++) {
                if (all[i] == '\r' && all[i + 1] == '\n' && all[i + 2] == '\r' && all[i + 3] == '\n') {
                    sep = i + 4;
                    break;
                }
            }
            if (sep < 0) return new byte[0];
            String headers = new String(all, 0, sep, StandardCharsets.ISO_8859_1);
            int len = -1;
            for (String line : headers.split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    try { len = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()); } catch (Exception ignored) {}
                }
            }
            if (len >= 0 && sep + len <= all.length) {
                return Arrays.copyOfRange(all, sep, sep + len);
            }
            return Arrays.copyOfRange(all, sep, all.length);
        } finally {
            sock.close();
        }
    }

    /**
     * 实时解析播放页, 返回带当次有效签名的 m3u8 直链; 失败返回 ""。
     * 每次调用都现生成 ECDH 密钥对, 不复用旧签名。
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

            String body = "{\"page_url\":\"" + pageUrl.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
            byte[] resp = requestBytes(BASE + "/public/resolve", "POST", body, accept);
            JSONObject o = open(pair, resp);
            if (o == null) return "";
            JSONObject line = o.optJSONObject("line");
            if (line == null) return "";
            String url = line.optString("url", "");
            return "null".equals(url) ? "" : url;
        } catch (Exception e) {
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
