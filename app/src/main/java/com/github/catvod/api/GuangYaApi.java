package com.github.catvod.api;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.net.OkResult;
import com.github.catvod.spider.Init;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Notify;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.QRCode;
import com.github.catvod.utils.ResUtil;
import com.google.gson.JsonObject;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 光鸭云盘扫码登录（OAuth 2.0 Device Authorization Grant）
 * <p>
 * 流程：
 * 1. POST https://account.guangyapan.com/v1/auth/device/code
 *    返回 device_code / verification_uri_complete / expires_in / interval
 * 2. 把 verification_uri_complete 渲染成二维码，用光鸭App扫码确认
 * 3. 按 interval 轮询 POST /v1/auth/token（grant_type=urn:ietf:params:oauth:grant-type:device_code）
 *    返回 authorization_pending / slow_down 继续轮询，成功返回 access_token / refresh_token
 * 4. 刷新：同端点 grant_type=refresh_token
 * <p>
 * 缓存文件：/sdcard/TV/.guangya
 */
public class GuangYaApi {

    private static final String ACCOUNT_BASE = "https://account.guangyapan.com";
    private static final String DEVICE_CODE_URL = ACCOUNT_BASE + "/v1/auth/device/code";
    private static final String TOKEN_URL = ACCOUNT_BASE + "/v1/auth/token";
    private static final String CLIENT_ID = "aMe_SVSlkrbQXpUT";
    private static final String CLIENT_SECRET = "FNAfp5IFEfCn5MYsIUTewg";
    private static final String APP_VERSION = "1.0.2";
    private static final String SDK_VERSION = "9.0.2";
    private static final String PROTOCOL_VERSION = "301";
    private static final String USER_AGENT = "GuangyapanPC/" + APP_VERSION;
    private static final String GRANT_DEVICE = "urn:ietf:params:oauth:grant-type:device_code";

    private volatile String deviceId = "";
    private volatile String accessToken = "";
    private volatile String refreshToken = "";
    private volatile long expiresAt;

    private volatile String deviceCode;
    private volatile long pollExpireAt;
    private volatile ScheduledExecutorService service;
    private AlertDialog dialog;

    private GuangYaApi() {
        loadCache();
    }

    private static class Loader {
        static volatile GuangYaApi INSTANCE = new GuangYaApi();
    }

    public static GuangYaApi get() {
        return Loader.INSTANCE;
    }

    public File getCache() {
        return Path.tv("guangya");
    }

    private void loadCache() {
        JsonObject obj = Json.safeObject(Path.read(getCache()));
        deviceId = str(obj, "device_id");
        accessToken = str(obj, "access_token");
        refreshToken = str(obj, "refresh_token");
        expiresAt = num(obj, "expires_at");
    }

    private void saveCache() {
        JsonObject obj = new JsonObject();
        obj.addProperty("device_id", deviceId);
        obj.addProperty("access_token", accessToken);
        obj.addProperty("refresh_token", refreshToken);
        obj.addProperty("expires_at", expiresAt);
        Path.write(getCache(), obj.toString());
    }

    private String getDeviceId() {
        if (deviceId == null || deviceId.length() != 32) {
            deviceId = UUID.randomUUID().toString().replace("-", "").toLowerCase();
            saveCache();
        }
        return deviceId;
    }

    private Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json");
        headers.put("x-client-id", CLIENT_ID);
        headers.put("x-device-id", getDeviceId());
        headers.put("x-client-version", APP_VERSION);
        headers.put("x-sdk-version", SDK_VERSION);
        headers.put("x-protocol-version", PROTOCOL_VERSION);
        headers.put("Accept-Language", "zh-CN");
        headers.put("User-Agent", USER_AGENT);
        return headers;
    }

    /**
     * 发起扫码登录：请求 device/code，弹出二维码并开始轮询
     */
    public void startScan() {
        Init.execute(this::requestDeviceCode);
    }

    private void requestDeviceCode() {
        try {
            JsonObject meta = new JsonObject();
            meta.addProperty("scene", "pc_login");
            JsonObject body = new JsonObject();
            body.addProperty("scope", "user");
            body.addProperty("client_id", CLIENT_ID);
            body.add("meta", meta);
            OkResult result = OkHttp.post(DEVICE_CODE_URL, body.toString(), headers());
            String text = result.getBody();
            SpiderDebug.log("光鸭 device/code HTTP " + result.getCode() + " " + text);
            JsonObject res = Json.safeObject(text);
            String code = str(res, "device_code");
            String qrUrl = str(res, "verification_uri_complete");
            if (qrUrl.isEmpty()) qrUrl = str(res, "verification_url");
            if (code.isEmpty() || qrUrl.isEmpty()) {
                Notify.show("光鸭扫码：获取二维码失败");
                return;
            }
            int expiresIn = (int) num(res, "expires_in");
            int interval = (int) num(res, "interval");
            if (expiresIn <= 0) expiresIn = 120;
            if (interval <= 0) interval = 2;
            deviceCode = code;
            pollExpireAt = System.currentTimeMillis() + expiresIn * 1000L;
            final String url = qrUrl;
            Init.run(() -> showQRCode(url));
            startService(interval);
        } catch (Exception e) {
            SpiderDebug.log("光鸭 device/code 异常：" + e.getMessage());
        }
    }

    private void showQRCode(String content) {
        try {
            int size = ResUtil.dp2px(240);
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
            ImageView image = new ImageView(Init.context());
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setImageBitmap(QRCode.getBitmap(content, size, 2));
            FrameLayout frame = new FrameLayout(Init.context());
            params.gravity = Gravity.CENTER;
            frame.addView(image, params);
            dialog = new AlertDialog.Builder(Init.getActivity()).setView(frame).setOnCancelListener(this::dismiss).setOnDismissListener(this::dismiss).show();
            if (dialog != null && dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }
            Notify.show("请使用光鸭App扫描二维码");
        } catch (Exception ignored) {
        }
    }

    private void startService(int interval) {
        stopServiceOnly();
        service = Executors.newScheduledThreadPool(1);
        service.scheduleWithFixedDelay(this::pollToken, interval, interval, TimeUnit.SECONDS);
    }

    private void pollToken() {
        try {
            String code = deviceCode;
            if (code == null || code.isEmpty()) return;
            if (System.currentTimeMillis() > pollExpireAt) {
                deviceCode = null;
                stopService();
                Notify.show("光鸭二维码已过期，请重新扫码");
                return;
            }
            JsonObject body = new JsonObject();
            body.addProperty("grant_type", GRANT_DEVICE);
            body.addProperty("device_code", code);
            body.addProperty("client_id", CLIENT_ID);
            body.addProperty("client_secret", CLIENT_SECRET);
            OkResult result = OkHttp.post(TOKEN_URL, body.toString(), headers());
            String text = result.getBody();
            JsonObject res = Json.safeObject(text);
            String error = str(res, "error");
            if (!error.isEmpty()) {
                if ("authorization_pending".equals(error) || "slow_down".equals(error)) return;
                SpiderDebug.log("光鸭轮询失败 HTTP " + result.getCode() + " " + text);
                deviceCode = null;
                stopService();
                Notify.show("access_denied".equals(error) ? "光鸭登录已取消" : "光鸭登录失败：" + error);
                return;
            }
            JsonObject data = res.has("data") && res.get("data").isJsonObject() ? res.getAsJsonObject("data") : res;
            String token = str(res, "access_token");
            if (token.isEmpty()) token = str(data, "access_token");
            if (token.isEmpty()) {
                SpiderDebug.log("光鸭轮询无 access_token HTTP " + result.getCode() + " " + text);
                return;
            }
            String refresh = str(res, "refresh_token");
            if (refresh.isEmpty()) refresh = str(data, "refresh_token");
            long expiresIn = num(res, "expires_in");
            if (expiresIn <= 0) expiresIn = num(data, "expires_in");
            accessToken = token;
            if (!refresh.isEmpty()) refreshToken = refresh;
            expiresAt = expiresIn > 0 ? System.currentTimeMillis() + expiresIn * 1000L : 0L;
            saveCache();
            deviceCode = null;
            stopService();
            SpiderDebug.log("光鸭登录成功，expires_in=" + expiresIn);
            Notify.show("光鸭登录成功");
        } catch (Exception e) {
            SpiderDebug.log("光鸭轮询异常：" + e.getMessage());
        }
    }

    /**
     * 用 refresh_token 换新 token（grant_type=refresh_token）
     */
    public boolean refreshToken() {
        String refresh = refreshToken;
        if (refresh == null || refresh.isEmpty()) return false;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("grant_type", "refresh_token");
            body.addProperty("refresh_token", refresh);
            body.addProperty("client_id", CLIENT_ID);
            body.addProperty("client_secret", CLIENT_SECRET);
            OkResult result = OkHttp.post(TOKEN_URL, body.toString(), headers());
            String text = result.getBody();
            JsonObject res = Json.safeObject(text);
            String error = str(res, "error");
            if (!error.isEmpty()) {
                SpiderDebug.log("光鸭刷新失败 HTTP " + result.getCode() + " " + text);
                if (result.getCode() == 400 || result.getCode() == 401 || result.getCode() == 403) {
                    accessToken = "";
                    refreshToken = "";
                    expiresAt = 0L;
                    saveCache();
                }
                return false;
            }
            JsonObject data = res.has("data") && res.get("data").isJsonObject() ? res.getAsJsonObject("data") : res;
            String token = str(res, "access_token");
            if (token.isEmpty()) token = str(data, "access_token");
            if (token.isEmpty()) return false;
            String next = str(res, "refresh_token");
            if (next.isEmpty()) next = str(data, "refresh_token");
            long expiresIn = num(res, "expires_in");
            if (expiresIn <= 0) expiresIn = num(data, "expires_in");
            accessToken = token;
            if (!next.isEmpty()) refreshToken = next;
            expiresAt = expiresIn > 0 ? System.currentTimeMillis() + expiresIn * 1000L : 0L;
            saveCache();
            SpiderDebug.log("光鸭 token 刷新成功，expires_in=" + expiresIn);
            return true;
        } catch (Exception e) {
            SpiderDebug.log("光鸭刷新异常：" + e.getMessage());
            return false;
        }
    }

    /**
     * 取可用的 access_token（缺失或即将过期时自动用 refresh_token 刷新）
     */
    public String getToken() {
        if (accessToken == null || accessToken.isEmpty()) {
            if (refreshToken != null && !refreshToken.isEmpty()) refreshToken();
        } else if (expiresAt > 0 && System.currentTimeMillis() >= expiresAt - 60000L && refreshToken != null && !refreshToken.isEmpty()) {
            refreshToken();
        }
        return accessToken == null ? "" : accessToken;
    }

    public boolean isLoggedIn() {
        return (accessToken != null && !accessToken.isEmpty()) || (refreshToken != null && !refreshToken.isEmpty());
    }

    /**
     * 清除登录缓存（保留/删除 .guangya 文件并重置 device_id）
     */
    public void clear() {
        stopServiceOnly();
        deviceCode = null;
        accessToken = "";
        refreshToken = "";
        expiresAt = 0L;
        deviceId = "";
        getCache().delete();
        Init.run(this::dismiss);
    }

    private void dismiss() {
        try {
            if (dialog != null) dialog.dismiss();
        } catch (Exception ignored) {
        }
    }

    private void dismiss(DialogInterface dialog) {
        stopServiceOnly();
    }

    private void stopServiceOnly() {
        if (service != null) {
            service.shutdownNow();
            service = null;
        }
    }

    private void stopService() {
        stopServiceOnly();
        Init.run(this::dismiss);
    }

    private static String str(JsonObject o, String key) {
        try {
            if (o != null && o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive()) {
                return o.get(key).getAsString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static long num(JsonObject o, String key) {
        try {
            if (o != null && o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive()) {
                return o.get(key).getAsLong();
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }
}
