package com.reawork.tftpatcher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 车型表：BLE 广播名 / 车辆 SN 的前四位 → 车型名称。
 *
 * 数据来源是仓库里的 app/src/main/assets/vehicle_models.json（随 APK 打包作为离线兜底），
 * 启动后由 {@link GitHubBridge} 从仓库拉取最新版本并替换；同一代号可对应多个车型。
 */
public final class VehicleModelCatalog {
    static final String ASSET_NAME = "vehicle_models.json";

    private static volatile Map<String, List<String>> models = new LinkedHashMap<>();
    private static volatile String source = "内置";
    private static volatile int version;
    private static volatile String updated = "";

    private VehicleModelCatalog() {
    }

    /** 从 APK 内置的 JSON 加载，作为离线兜底。 */
    static synchronized void loadBundled(Context context) {
        try (InputStream input = context.getAssets().open(ASSET_NAME)) {
            String json = new String(readAll(input), StandardCharsets.UTF_8);
            if (parse(json) != null) {
                models = parse(json);
                source = "内置";
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    /** 用远程 JSON 替换当前车型表；格式非法或为空时保留原表并返回 false。 */
    static synchronized boolean applyRemote(String json) {
        Map<String, List<String>> parsed = parse(json);
        if (parsed == null || parsed.isEmpty()) {
            return false;
        }
        models = parsed;
        source = "远程";
        return true;
    }

    /** 标记当前表的来源（如上次成功拉取后缓存在本机的版本）。 */
    static synchronized void markSource(String name) {
        source = name;
    }

    private static Map<String, List<String>> parse(String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONArray entries = root.optJSONArray("models");
            if (entries == null) {
                return null;
            }
            Map<String, List<String>> result = new LinkedHashMap<>();
            for (int index = 0; index < entries.length(); index++) {
                JSONObject entry = entries.optJSONObject(index);
                if (entry == null) {
                    continue;
                }
                String code = normalize(entry.optString("code"));
                String name = entry.optString("name").trim();
                if (code.length() != 4 || name.isEmpty()) {
                    continue;
                }
                List<String> names = result.computeIfAbsent(code, ignored -> new ArrayList<>());
                if (!names.contains(name)) {
                    names.add(name);
                }
            }
            version = root.optInt("version", 0);
            updated = root.optString("updated", "");
            return result;
        } catch (Exception error) {
            return null;
        }
    }

    public static Match find(String advertisedSerial) {
        String serial = normalize(advertisedSerial);
        if (serial.length() < 4) {
            return null;
        }
        List<String> names = models.get(serial.substring(0, 4));
        if (names == null || names.isEmpty()) {
            return null;
        }
        return new Match(serial.substring(0, 4), String.join(" / ", new LinkedHashSet<>(names)));
    }

    public static String displayName(String advertisedSerial) {
        Match match = find(advertisedSerial);
        return match == null ? null : match.displayName;
    }

    public static String codeOf(String advertisedSerial) {
        String serial = normalize(advertisedSerial);
        return serial.length() >= 4 ? serial.substring(0, 4) : "";
    }

    public static boolean isKnownSerial(String advertisedSerial) {
        String serial = normalize(advertisedSerial);
        if (!serial.matches("^[A-Z0-9]{15}$")) {
            return false;
        }
        return models.containsKey(serial.substring(0, 4));
    }

    static String source() {
        return source;
    }

    static int version() {
        return version;
    }

    static String updated() {
        return updated;
    }

    static int size() {
        return models.size();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.US);
    }

    private static byte[] readAll(InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    public static final class Match {
        public final String code;
        public final String displayName;

        Match(String code, String displayName) {
            this.code = code;
            this.displayName = displayName;
        }
    }
}
