package com.github.catvod.spider;

import android.util.Base64;

import com.github.catvod.crawler.SpiderDebug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 央视频投屏源设备协议，移植自 ysp 的 YspCastClient.kt。
 * 会话建立（app/start → 设备注册 → 心跳）与取流（live/01 → live/02 → VDN 签名）。
 * 设备身份持久化到 /sdcard/TV/.ysp_device.json，跨重启复用同一台「设备」。
 */
class YspCast {

    static class StreamResult {
        final String url;
        final Map<String, String> headers;

        StreamResult(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }
    }

    private static class Session {
        String androidId;
        String guid;
        String profileJson;
        String xUid;
        String fingerprint;
        String sessionKey;
        Map<String, String> identityHeaders;
    }

    private static final String AK = "9f5c54c4ed0e50109b800f7e28fec205";
    private static final String VERSION = "1.4.1";
    private static final String DEVICE_NAME = "央视频电视投屏助手";
    private static final String SCREEN_PARAM = "7680-4320-260";
    private static final String CAST_MODEL = "OLED77Z3PCA";
    private static final String REPORT_APP_KEY = "1178c84d-4818-44ff-b415-02106e87e144";
    private static final String LIVE_USER_ID = "BAEBFF2B-C516-4F34-ABC0-A824A6461CBD";
    private static final String APP_START_URL = "https://ytpaddr.cctv.cn/gsnw/api/app/start/v1/01";
    private static final String CLOUD_GET_URL = "https://ytpcloudws.cctv.cn/cloudps/wssapi/device/v2/get";
    private static final String CLOUD_REGISTER_URL = "https://ytpcloudws.cctv.cn/cloudps/wssapi/device/v2/register";
    private static final String REPORT_URL = "https://ytpdata.cctv.cn/das/app/data/message/single";
    private static final String LIVE_V1_01_URL = "https://ytpaddr.cctv.cn/gsnw/api/live/v1/01";
    private static final String LIVE_V1_02_URL = "https://ytpaddr.cctv.cn/gsnw/api/live/v1/02";
    private static final String VDN_URL = "https://ytpvdn.cctv.cn/cctvmobileinf/rest/cctv/videoliveUrl/getstream";
    private static final String RSA_PUBLIC_KEY_B64 = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAkKeLy4ywWLSnBkwRyqYgF3HMIj05V5uuh5HjyEsZOWnu1NHu3jPQv3sr32wwQNYv5qapsNXmNgLUDHtgHZxqPQAYXltjSRc0qhcD286t62wOIHId8zXS3s1Jy4rgU4qjQWzI9rp/1sE0pMsmwTaJa4zuJ5iz8VwF8Av5oJ1k+HxY+/HLnjNlW1hmWLpuDYmkZYuAoTHa1VGeHQh9FEKI8ZcL3GTQphShUoC+Kg3P1hGUVTtCYapmzPS5lkAdwebuzwvTCfGiTErYZCnPBUSeV7BVlgjtLYIi29KvF0a8FHsJMfe/UdHcyW/RihsIYOtDQcRRpFGXyPXbVrzFJse24QIDAQAB";
    private static final String DEVICE_FILE = "/sdcard/TV/.ysp_device.json";
    private static final long DEVICE_ROTATE_COOLDOWN_MS = 120_000L;
    private static final long TIMEOUT_MS = 15_000L;

    /** 全局取票串行锁，防同设备交错顶掉 sessionKey。 */
    static final Semaphore GATE = new Semaphore(1);

    private static Session session;
    private static String deviceJson;
    private static long lastHeartbeatAt;
    private static final AtomicBoolean heartbeatInFlight = new AtomicBoolean(false);
    private static long lastRotateAt;
    private static long lastPaceAt;

    /** 取投屏流入口（含重试/重建/轮换链），失败返回 null 回落匿名。调用方须持有 GATE。 */
    static StreamResult castUrls(String liveId) {
        try {
            Session s = ensureSessionCached();
            if (s == null) return null;
            StreamResult result = attempt(s, liveId);
            if (result != null) return result;
            result = attempt(s, liveId);
            if (result != null) return result;
            session = null;
            s = ensureSessionCached();
            if (s != null) {
                result = attempt(s, liveId);
                if (result != null) return result;
            }
            long now = System.currentTimeMillis();
            if (now - lastRotateAt > DEVICE_ROTATE_COOLDOWN_MS) {
                lastRotateAt = now;
                SpiderDebug.log("[YSP] cast rotate device");
                session = null;
                deviceJson = null;
                s = ensureSession(null);
                if (s != null) {
                    session = s;
                    return attempt(s, liveId);
                }
            }
            return null;
        } catch (Exception e) {
            SpiderDebug.log("[YSP] castUrls failed: " + e.getMessage());
            return null;
        }
    }

    private static StreamResult attempt(Session s, String liveId) {
        try {
            return resolveStream(s, liveId);
        } catch (Exception e) {
            return null;
        }
    }

    private static Session ensureSessionCached() {
        if (session != null) return session;
        if (deviceJson == null) deviceJson = loadDevice();
        session = ensureSession(deviceJson);
        return session;
    }

    private static Session ensureSession(String savedJson) {
        try {
            Session s = new Session();
            JSONObject saved = savedJson != null ? new JSONObject(savedJson) : new JSONObject();
            s.androidId = saved.optString("android_id", "");
            if (s.androidId.isEmpty()) s.androidId = randomHex(16);
            s.guid = saved.optString("guid", "");
            s.profileJson = saved.optString("profile", "");
            JSONObject profile = s.profileJson.isEmpty() ? defaultProfile() : new JSONObject(s.profileJson);
            if (s.profileJson.isEmpty()) s.profileJson = profile.toString();
            profile.put("android_id", s.androidId);
            s.xUid = computeXUid(profile, s.androidId);

            long now = System.currentTimeMillis();
            s.fingerprint = computeFingerprint(s.xUid, now);
            s.identityHeaders = identityHeaders(s);

            // 1. app/start
            pace();
            Map<String, String> headers = new LinkedHashMap<>(s.identityHeaders);
            headers.put("Content-Type", "application/json");
            headers.put("X-Timestamp", String.valueOf(now));
            headers.put("X-Fingerprint", s.fingerprint);
            headers.put("X-Nonce", UUID.randomUUID().toString());
            headers.put("UID", "");
            JSONObject body = new JSONObject();
            body.put("key", "app_start_d1");
            body.put("value", reportValue(profile, s.xUid, now));
            YspHttp.Result resp = YspHttp.post(APP_START_URL, body.toString(), "application/json", headers, TIMEOUT_MS);
            if (resp.code < 200 || resp.code >= 300) return null;
            JSONObject json = new JSONObject(resp.text());
            String encKey = dataString(json, "key");
            if (encKey == null || encKey.isEmpty()) return null;
            s.sessionKey = aesGcmDecryptB64(encKey, s.fingerprint.substring(0, 32));
            if (s.sessionKey == null || s.sessionKey.isEmpty()) return null;

            // 2. 设备注册（仅 guid 为空）
            if (s.guid.isEmpty()) {
                s.guid = registerDevice(s);
                if (s.guid == null || s.guid.isEmpty()) return null;
                saveDevice(s);
            }

            // 3. 心跳（失败不使会话失败）
            heartbeat(s, profile, true);
            SpiderDebug.log("[YSP] cast session ready");
            return s;
        } catch (Exception e) {
            SpiderDebug.log("[YSP] cast session failed: " + e.getMessage());
            return null;
        }
    }

    private static String registerDevice(Session s) throws Exception {
        String deviceId = rsaEncryptB64(s.xUid);
        JSONObject body = new JSONObject();
        body.put("device_name", DEVICE_NAME);
        body.put("device_id", deviceId);
        pace();
        YspHttp.Result resp = YspHttp.post(CLOUD_GET_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
        if (resp.code >= 200 && resp.code < 300) {
            JSONObject json = new JSONObject(resp.text());
            int result = resultCode(json);
            String guid = dataString(json, "guid");
            if (result == 0 && guid != null && !guid.isEmpty()) return guid;
            if (result != 601 && result != 2) return null;
        }
        int lastResult = -1;
        for (int i = 0; i < 2; i++) {
            pace();
            resp = YspHttp.post(CLOUD_REGISTER_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
            if (resp.code < 200 || resp.code >= 300) continue;
            JSONObject json = new JSONObject(resp.text());
            lastResult = resultCode(json);
            String guid = dataString(json, "guid");
            if (guid != null && !guid.isEmpty()) return guid;
            if (lastResult != 695) break;
        }
        if (lastResult == 0 || lastResult == 2 || lastResult == 694) {
            pace();
            resp = YspHttp.post(CLOUD_GET_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
            if (resp.code >= 200 && resp.code < 300) {
                return dataString(new JSONObject(resp.text()), "guid");
            }
        }
        return null;
    }

    private static void ensureHeartbeat(Session s, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastHeartbeatAt < 30_000L) return;
        if (!force && !heartbeatInFlight.compareAndSet(false, true)) return;
        try {
            JSONObject profile = new JSONObject(s.profileJson);
            profile.put("android_id", s.androidId);
            heartbeat(s, profile, force);
        } catch (Exception ignored) {
        } finally {
            heartbeatInFlight.set(false);
        }
    }

    private static void heartbeat(Session s, JSONObject profile, boolean force) {
        try {
            long now = System.currentTimeMillis();
            JSONObject value = reportValue(profile, s.xUid, now);
            value.put("network_type", "WiFi");
            value.put("guid", s.guid);
            value.put("other", "");
            JSONObject body = new JSONObject();
            body.put("key", "app_heartbeat");
            body.put("value", value);
            pace();
            YspHttp.Result resp = YspHttp.post(REPORT_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
            if (resp.code >= 200 && resp.code < 300) {
                lastHeartbeatAt = System.currentTimeMillis();
            } else if (force) {
                lastHeartbeatAt = 0;
            }
        } catch (Exception e) {
            if (force) lastHeartbeatAt = 0;
        }
    }

    private static StreamResult resolveStream(Session s, String liveId) throws Exception {
        ensureHeartbeat(s, false);
        // live/01
        JSONObject body = new JSONObject();
        body.put("screenParam", SCREEN_PARAM);
        body.put("rate", "");
        body.put("systemType", "ios");
        body.put("model", CAST_MODEL);
        body.put("id", liveId);
        body.put("userId", LIVE_USER_ID);
        body.put("clientSign", "cctvVideo");
        JSONObject deviceId = new JSONObject();
        deviceId.put("serial", "");
        deviceId.put("imei", "");
        deviceId.put("android_id", "");
        body.put("deviceId", deviceId);
        pace();
        YspHttp.Result resp = YspHttp.post(LIVE_V1_01_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
        if (resp.code < 200 || resp.code >= 300) {
            ensureHeartbeat(s, true);
            pace();
            resp = YspHttp.post(LIVE_V1_01_URL, body.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
            if (resp.code < 200 || resp.code >= 300) return null;
        }
        JSONObject json = new JSONObject(resp.text());
        JSONObject data = json.optJSONObject("data");
        if (data == null) return null;
        JSONArray videos = data.optJSONArray("videoList");
        if (videos == null) videos = data.optJSONArray("videos");
        if (videos == null) return null;
        List<JSONObject> candidates = new ArrayList<>();
        for (int i = 0; i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v != null && !v.optString("url", "").isEmpty()) candidates.add(v);
        }
        Collections.sort(candidates, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int ra = "36p".equals(a.optString("rate")) ? 0 : 1;
                int rb = "36p".equals(b.optString("rate")) ? 0 : 1;
                return Integer.compare(ra, rb);
            }
        });
        String liveUrl = null;
        for (JSONObject v : candidates) {
            String url = v.optString("url");
            if (url.startsWith("http")) {
                liveUrl = url;
                break;
            }
            String decrypted = aesGcmDecryptB64(url, s.sessionKey);
            if (decrypted != null && !decrypted.isEmpty()) {
                liveUrl = decrypted;
                break;
            }
        }
        if (liveUrl == null) return null;

        // live/02（不 pace）
        JSONObject body2 = new JSONObject();
        body2.put("guid", aesGcmEncryptB64("", s.sessionKey));
        resp = YspHttp.post(LIVE_V1_02_URL, body2.toString(), "application/json", freshHeaders(s), TIMEOUT_MS);
        if (resp.code < 200 || resp.code >= 300) return null;
        json = new JSONObject(resp.text());
        String encSecret = dataString(json, "appSecret");
        if (encSecret == null) encSecret = dataString(json, "app_secret");
        if (encSecret == null || encSecret.isEmpty()) return null;
        String appSecret = aesGcmDecryptB64(encSecret, s.sessionKey);
        if (appSecret == null || appSecret.isEmpty()) return null;

        // VDN getstream
        String rand = randomHex(16);
        String sign = md5Hex(AK + appSecret + rand);
        Map<String, String> headers = freshHeaders(s);
        headers.put("Content-Type", "application/x-www-form-urlencoded");
        headers.put("APPID", AK);
        headers.put("APPSIGN", sign);
        headers.put("APPRANDOMSTR", rand);
        String appcommon = "{\"adid\":\"\",\"an\":\"" + DEVICE_NAME + "\",\"ap\":\"cctv_app_tv\",\"av\":\"" + VERSION + "\"}";
        String form = "appcommon=" + java.net.URLEncoder.encode(appcommon, "UTF-8")
                + "&url=" + java.net.URLEncoder.encode(liveUrl, "UTF-8");
        pace();
        resp = YspHttp.post(VDN_URL, form, "application/x-www-form-urlencoded", headers, TIMEOUT_MS);
        if (resp.code < 200 || resp.code >= 300) return null;
        json = new JSONObject(resp.text());
        String succeed = json.optString("succeed", "").replace("\"", "").trim();
        if (!"1".equals(succeed)) return null;
        String url = json.optString("url", "");
        if (url.isEmpty()) return null;

        Map<String, String> playHeaders = new LinkedHashMap<>();
        playHeaders.put("UID", s.androidId);
        playHeaders.put("APPID", AK);
        playHeaders.put("APPRANDOMSTR", rand);
        playHeaders.put("APPSIGN", sign);
        playHeaders.put("Referer", "api.cctv.cn");
        playHeaders.put("User-Agent", "cctv_app_tv");
        return new StreamResult(url, playHeaders);
    }

    // ---------- 身份与工具 ----------

    private static JSONObject defaultProfile() throws Exception {
        JSONObject p = new JSONObject();
        p.put("board", "lg8k");
        p.put("brand", "LG");
        p.put("build_type", "user");
        p.put("device", "lg_oled77z3pca");
        p.put("display", "OLED77Z3PCA-user 13 LGTV.2023.OLED77Z3 2024 release-keys");
        p.put("fingerprint", "LGE/lg_oled77z3pca/lg_oled77z3pca:13/LGTV.2023.OLED77Z3/2024:user/release-keys");
        p.put("hardware", "alpha9gen6");
        p.put("host", "lg-tv-build");
        p.put("mac", "f6:7e:7f:59:d4:62");
        p.put("manufacturer", "LGE");
        p.put("model", "OLED77Z3PCA");
        p.put("product", "lg_oled77z3pca");
        p.put("report_model", "OLED77Z3PCA");
        p.put("resolution", "7680*4320");
        p.put("tags", "release-keys");
        p.put("user", "build");
        p.put("version_id", "LGTV.2023.OLED77Z3");
        return p;
    }

    private static String computeXUid(JSONObject profile, String androidId) throws Exception {
        String[] fields = {"hardware", "board", "brand", "device", "manufacturer", "model", "product", "tags", "build_type", "user", "resolution", "mac"};
        StringBuilder buildStr = new StringBuilder("1698");
        for (String f : fields) buildStr.append(profile.optString(f, ""));
        String uuidPart = String.format("%016x%016x", (long) buildStr.toString().hashCode(), (long) profile.optString("model", "").hashCode());
        return shaHex("SHA-1", androidId + "|" + uuidPart).toUpperCase();
    }

    private static String computeFingerprint(String xUid, long nowMs) throws Exception {
        long day0 = 86400000L * ((nowMs / 1000 + 28800) / 86400) - 28800000L;
        return shaHex("SHA-256", shaHex("SHA-256", AK + xUid + nowMs + day0));
    }

    private static Map<String, String> identityHeaders(Session s) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json");
        h.put("Accept-Language", "zh-CN,zh;q=0.8");
        h.put("Referer", "api.cctv.cn");
        h.put("User-Agent", "cctv_app_tv");
        h.put("UID", s.androidId);
        h.put("appChannel", "dangbei");
        h.put("X-Uid", s.xUid);
        h.put("X-Fingerprint", s.fingerprint);
        h.put("X-Version", VERSION);
        h.put("Content-Type", "application/json; charset=utf-8");
        h.put("Accept-Encoding", "gzip");
        h.put("Cache-Control", "no-cache");
        return h;
    }

    private static Map<String, String> freshHeaders(Session s) {
        Map<String, String> h = new LinkedHashMap<>(s.identityHeaders);
        h.put("X-Timestamp", String.valueOf(System.currentTimeMillis()));
        h.put("X-Nonce", UUID.randomUUID().toString());
        h.put("Content-Type", "application/json");
        return h;
    }

    private static JSONObject reportValue(JSONObject profile, String xUid, long nowMs) throws Exception {
        JSONObject v = new JSONObject();
        v.put("cctv_id", trunc(xUid, 64));
        v.put("device_id", trunc(profile.optString("android_id", ""), 64));
        v.put("idfa", "");
        v.put("idfv", "");
        v.put("user_id", "");
        v.put("app_key", trunc(REPORT_APP_KEY, 64));
        v.put("imei", "");
        v.put("android_id", trunc(profile.optString("android_id", ""), 64));
        v.put("mac", trunc(profile.optString("mac", ""), 64));
        v.put("device_builder_type", trunc(profile.optString("build_type", ""), 64));
        v.put("device_hardware", trunc(profile.optString("hardware", ""), 64));
        v.put("device_board", trunc(profile.optString("board", ""), 64));
        v.put("device_brand", trunc(profile.optString("brand", ""), 64));
        v.put("device_params", trunc(profile.optString("device", ""), 64));
        v.put("device_display", trunc(profile.optString("display", ""), 64));
        v.put("device_version_id", trunc(profile.optString("version_id", ""), 64));
        v.put("device_host", trunc(profile.optString("host", ""), 128));
        v.put("device_product", trunc(profile.optString("product", ""), 64));
        v.put("device_tags", trunc(profile.optString("tags", ""), 64));
        v.put("device_user", trunc(profile.optString("user", ""), 30));
        v.put("device_fingerprint", trunc(profile.optString("fingerprint", ""), 128));
        v.put("device_manufacturer", trunc(profile.optString("manufacturer", ""), 64));
        String reportModel = profile.optString("report_model", "");
        v.put("device_model", trunc(reportModel.isEmpty() ? profile.optString("model", "") : reportModel, 50));
        v.put("device_resolution", trunc(profile.optString("resolution", ""), 20));
        v.put("system_type", "Android");
        v.put("device_type", "TV");
        v.put("app_language", "CHINESE");
        v.put("app_version", VERSION);
        v.put("sdk_version", "");
        v.put("os_version", "13");
        v.put("app_channel", "dangbei");
        v.put("data_time", trunc(String.valueOf(nowMs), 13));
        return v;
    }

    private static synchronized void pace() {
        long now = System.currentTimeMillis();
        long wait = lastPaceAt + 1000 - now;
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        lastPaceAt = System.currentTimeMillis();
    }

    private static String dataString(JSONObject json, String key) {
        Object data = json.opt("data");
        if (data instanceof JSONObject) {
            String value = ((JSONObject) data).optString(key, "");
            return value.isEmpty() ? null : value;
        }
        if (data instanceof String) return (String) data;
        return null;
    }

    private static int resultCode(JSONObject json) {
        Object result = json.opt("result");
        if (result instanceof Number) return ((Number) result).intValue();
        if (result instanceof String) {
            try {
                return Integer.parseInt((String) result);
            } catch (Exception ignored) {
            }
        }
        Object code = json.opt("code");
        if (code instanceof Number) return ((Number) code).intValue();
        if (code instanceof String) {
            try {
                return Integer.parseInt((String) code);
            } catch (Exception ignored) {
            }
        }
        return -1;
    }

    private static String loadDevice() {
        try {
            File file = new File(DEVICE_FILE);
            if (!file.exists()) return null;
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static void saveDevice(Session s) {
        try {
            JSONObject saved = new JSONObject();
            saved.put("android_id", s.androidId);
            saved.put("guid", s.guid);
            saved.put("profile", s.profileJson);
            deviceJson = saved.toString();
            File file = new File(DEVICE_FILE);
            if (file.getParentFile() != null) file.getParentFile().mkdirs();
            java.io.FileOutputStream out = new java.io.FileOutputStream(file);
            out.write(deviceJson.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception e) {
            SpiderDebug.log("[YSP] save device failed: " + e.getMessage());
        }
    }

    // ---------- 加密工具 ----------

    private static byte[] normalizeKey(String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        byte[] key = new byte[32];
        System.arraycopy(raw, 0, key, 0, Math.min(raw.length, 32));
        return key;
    }

    static String aesGcmDecryptB64(String b64, String keyStr) {
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            if (raw.length <= 12) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(normalizeKey(keyStr), "AES"),
                    new GCMParameterSpec(128, raw, 0, 12));
            byte[] plain = cipher.doFinal(raw, 12, raw.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    static String aesGcmEncryptB64(String s, String keyStr) throws Exception {
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(normalizeKey(keyStr), "AES"),
                new GCMParameterSpec(128, nonce));
        byte[] enc = cipher.doFinal(s.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[nonce.length + enc.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(enc, 0, out, nonce.length, enc.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String rsaEncryptB64(String plain) throws Exception {
        byte[] keyBytes = Base64.decode(RSA_PUBLIC_KEY_B64, Base64.DEFAULT);
        java.security.PublicKey publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(keyBytes));
        // 不用 OAEPParameterSpec/MGF1ParameterSpec（API 26+，Android 6 类加载即 Error）；
        // transformation 名已指定 OAEP SHA-256 + MGF1，与原参数等价
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey);
        return Base64.encodeToString(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    }

    private static String shaHex(String algorithm, String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance(algorithm);
        byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static String md5Hex(String input) throws Exception {
        return shaHex("MD5", input);
    }

    private static String randomHex(int length) {
        String chars = "0123456789abcdef";
        java.util.Random random = new java.util.Random();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) sb.append(chars.charAt(random.nextInt(16)));
        return sb.toString();
    }

    private static String trunc(String s, int n) {
        return s == null ? "" : (s.length() > n ? s.substring(0, n) : s);
    }
}
