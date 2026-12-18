package com.tracedebug;

import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 与 GitHub 通信：从公开 Gist 拉取最新车型表（无需登录），把车型表未收录的设备上报为仓库 Issue。
 *
 * 上报使用打包时注入的细粒度 Token（只对本仓库授予 Issues 写权限）。未配置 Token 时只跳过上报，
 * 车型表同步不受影响。
 */
final class GitHubBridge {
    static final String OWNER = BuildConfig.GITHUB_OWNER;
    static final String REPO = BuildConfig.GITHUB_REPO;
    /** 公开 Gist 的 raw 地址，任何人可读；在 build.gradle 中配置。 */
    static final String CATALOG_URL = BuildConfig.GITHUB_CATALOG_URL;
    private static final String API = "https://api.github.com/repos/" + OWNER + "/" + REPO;
    private static final int TIMEOUT_MS = 12000;

    private GitHubBridge() {
    }

    static boolean isConfigured() {
        return !BuildConfig.GITHUB_TOKEN.isEmpty();
    }

    /** 读取公开 Gist 中的 vehicle_models.json 原文，不需要 Token。 */
    static String fetchCatalogJson() throws IOException {
        return request("GET", CATALOG_URL, "application/json", null, false);
    }

    /**
     * 为车型表未收录的设备创建「车型识别」Issue，返回 Issue 的网页地址。
     *
     * @param serial BLE 广播名 / 车辆 SN
     * @param code   SN 前四位代号
     */
    static String reportUnknownModel(String serial, String code, int rssi) throws IOException {
        String title = "车型识别 · 未知车型 (" + code + ") · " + serial;
        String body = "| 项目 | 值 |\n|---|---|\n"
                + "| 车型 | 未知车型（车型表未收录，请补充 `" + code + "`） |\n"
                + "| 代号 | `" + code + "` |\n"
                + "| 蓝牙名 / SN | `" + serial + "` |\n"
                + "| 信号强度 | " + rssi + " dBm |\n"
                + "| App 版本 | " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") |\n"
                + "| Android | " + Build.VERSION.RELEASE + " / " + Build.MODEL + " |\n"
                + "| 时间 | " + timeStamp() + " |\n"
                + "\n> 由 Trace debug 在用户选择连接该设备后自动创建（车型表中无此前 4 位代号）。";
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("body", body);
        } catch (Exception error) {
            throw new IOException("无法构造上报内容", error);
        }
        String response = request("POST", API + "/issues", "application/json", payload.toString(), true);
        try {
            return new JSONObject(response).optString("html_url", "");
        } catch (Exception error) {
            return "";
        }
    }

    private static String request(String method, String address, String accept, String body, boolean auth) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestMethod(method);
        connection.setRequestProperty("User-Agent", "TraceDebug/" + BuildConfig.VERSION_NAME);
        connection.setRequestProperty("Accept", accept);
        if (auth) {
            connection.setRequestProperty("Authorization", "Bearer " + BuildConfig.GITHUB_TOKEN);
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        }
        try {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(data.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(data);
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String response = stream == null ? "" : new String(readAll(stream), StandardCharsets.UTF_8);
            if (status >= 400) {
                throw new IOException("GitHub HTTP " + status + " " + shorten(response));
            }
            return response;
        } finally {
            connection.disconnect();
        }
    }

    private static String timeStamp() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm (XXX)", Locale.CHINA);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return format.format(new Date());
    }

    private static String shorten(String value) {
        String message = value;
        try {
            message = new JSONObject(value).optString("message", value);
        } catch (Exception ignored) {
        }
        return message.length() > 120 ? message.substring(0, 120) + "…" : message;
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
