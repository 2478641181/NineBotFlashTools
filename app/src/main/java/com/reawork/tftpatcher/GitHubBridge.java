package com.reawork.tftpatcher;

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
 * 与 GitHub 仓库通信：拉取最新车型表、把识别到的车型上报为 Issue。
 *
 * 仓库是私有的，所有请求都带打包时注入的细粒度 Token（只对该仓库授予
 * Issues 写 + Contents 读）。未配置 Token 时所有操作直接跳过。
 */
final class GitHubBridge {
    static final String OWNER = BuildConfig.GITHUB_OWNER;
    static final String REPO = BuildConfig.GITHUB_REPO;
    static final String CATALOG_PATH = "app/src/main/assets/" + VehicleModelCatalog.ASSET_NAME;
    private static final String API = "https://api.github.com/repos/" + OWNER + "/" + REPO;
    private static final int TIMEOUT_MS = 12000;

    private GitHubBridge() {
    }

    static boolean isConfigured() {
        return !BuildConfig.GITHUB_TOKEN.isEmpty();
    }

    /** 读取仓库里的 vehicle_models.json 原文。 */
    static String fetchCatalogJson() throws IOException {
        return request("GET", API + "/contents/" + CATALOG_PATH, "application/vnd.github.raw+json", null);
    }

    /**
     * 创建车型识别 Issue，返回 Issue 的网页地址。
     *
     * @param serial BLE 广播名 / 车辆 SN
     * @param model  车型名称；车型表里没有时为 null
     * @param code   SN 前四位代号
     */
    static String reportModel(String serial, String model, String code, int rssi) throws IOException {
        String modelName = model == null ? "未知车型" : model;
        String title = "车型识别 · " + modelName + " (" + code + ") · " + serial;
        String body = "| 项目 | 值 |\n|---|---|\n"
                + "| 车型 | " + modelName + (model == null ? "（车型表未收录，请补充 `" + code + "`）" : "") + " |\n"
                + "| 代号 | `" + code + "` |\n"
                + "| 蓝牙名 / SN | `" + serial + "` |\n"
                + "| 信号强度 | " + rssi + " dBm |\n"
                + "| App 版本 | " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") |\n"
                + "| Android | " + Build.VERSION.RELEASE + " / " + Build.MODEL + " |\n"
                + "| 时间 | " + timeStamp() + " |\n"
                + "\n> 由九号刷写工具在用户选择连接该设备后自动创建。";
        JSONObject payload = new JSONObject();
        try {
            payload.put("title", title);
            payload.put("body", body);
        } catch (Exception error) {
            throw new IOException("无法构造上报内容", error);
        }
        String response = request("POST", API + "/issues", "application/json", payload.toString());
        try {
            return new JSONObject(response).optString("html_url", "");
        } catch (Exception error) {
            return "";
        }
    }

    private static String request(String method, String address, String accept, String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestMethod(method);
        connection.setRequestProperty("User-Agent", "NineBotFlashTools/" + BuildConfig.VERSION_NAME);
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("Authorization", "Bearer " + BuildConfig.GITHUB_TOKEN);
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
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
