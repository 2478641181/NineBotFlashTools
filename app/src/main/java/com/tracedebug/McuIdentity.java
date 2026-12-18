package com.tracedebug;

import java.util.Locale;

/**
 * MCU 固件/身份信息的解析工具。
 *
 * 解析规则来自售后 App（PdiRn.js）：
 * - 版本：2 字节，低字节在前；低字节高 4 位是次版本、低 4 位是修订号，高字节是主版本。
 * - 料号 PN：14 字节。首字节最高位为 1 时是 7-bit 紧凑编码（14 字节 → 16 个 ASCII），
 *   否则为普通 ASCII；0x00 / 0xFF 视为填充丢弃。
 */
final class McuIdentity {
    private McuIdentity() {
    }

    static String formatVersion(byte[] raw) {
        if (raw == null || raw.length < 2) {
            return "未知";
        }
        int low = raw[0] & 0xFF;
        int high = raw[1] & 0xFF;
        int value = low | (high << 8);
        return String.format(
                Locale.US,
                "V%d.%d.%d (0x%03X)",
                high,
                (low >> 4) & 0x0F,
                low & 0x0F,
                value
        );
    }

    static String decodePn(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return "未知";
        }
        int length = Math.min(raw.length, 14);
        if ((raw[0] & 0x80) == 0) {
            StringBuilder ascii = new StringBuilder();
            for (int index = 0; index < length; index++) {
                int value = raw[index] & 0xFF;
                if (value == 0 || value == 0xFF) {
                    continue;
                }
                ascii.append((char) value);
            }
            String text = ascii.toString().trim();
            return text.isEmpty() ? hex(raw) : text;
        }

        int total = (8 * length) / 7;
        int accumulator = 0;
        int bits = 0;
        int index = 0;
        StringBuilder packed = new StringBuilder();
        for (int produced = 0; produced < total; produced++) {
            if (bits < 7 && index < length) {
                accumulator = (accumulator << 8) | (raw[index++] & 0xFF);
                bits += 8;
            }
            int value = (accumulator >>> (bits - 7)) & 0x7F;
            bits -= 7;
            if (value != 0 && value != 0x7F) {
                packed.append((char) value);
            }
        }
        String text = packed.toString().trim();
        return text.isEmpty() ? hex(raw) : text;
    }

    static String hex(byte[] raw) {
        StringBuilder builder = new StringBuilder(raw.length * 3);
        for (byte value : raw) {
            if (builder.length() > 0) {
                builder.append(' ');
            }
            builder.append(String.format(Locale.US, "%02X", value & 0xFF));
        }
        return builder.toString();
    }

    /** 只做最基本的合理性检查：不解析容器，售后包里的镜像原样刷入。 */
    static String firmwareIssue(byte[] firmware) {
        if (firmware == null || firmware.length == 0) {
            return "MCU 固件为空";
        }
        if (firmware.length < 4096) {
            return "文件太小（" + firmware.length + " 字节），不是 MCU 镜像";
        }
        if (firmware.length > 8 * 1024 * 1024) {
            return "文件超过 8 MB，不是 MCU 镜像";
        }
        return null;
    }
}
