package com.reawork.tftpatcher;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class VehicleBleClient {
    /** DIS / TFT / MCU 三种 IAP 刷写共用的进度回调。 */
    interface OtaListener {
        void onStage(String message);

        void onProgress(int percent, int packetIndex, int packetCount);
    }

    /** MCU 主控在售后 App 里的统一逻辑地址；0x02 = 电摩/新平台 MCU，0x20/0x21 = 滑板车 ESC。 */
    static final int[] MCU_ADDRESS_CANDIDATES = {0x02, 0x20, 0x21};

    private static final int DIS_BOARD_ID = 0x01;
    private static final int TFT_BOARD_ID = 0x23;
    private static final int PROTOCOL2_BT_ID = 0x3E;
    private static final int CMD_READ = 1;
    private static final int CMD_READ_ACK = 4;
    private static final int CMD_IAP_BEGIN = 7;
    private static final int CMD_IAP_WRITE = 8;
    private static final int CMD_IAP_CRC = 9;
    private static final int CMD_IAP_RESET = 10;
    private static final int MCU_VERSION_INDEX = 0x28;
    private static final int MCU_PN_INDEX = 0x10;
    private static final int MCU_IAP_LENGTH = 128;
    /** 售后 App 的 translate_mode：1=定长平铺，2=4096 分块（motor 类默认）。 */
    private static final int MCU_TRANS_MODE_FLAT = 1;
    private static final int MCU_TRANS_MODE_BLOCK = 2;
    private static final int MCU_BLOCK_SIZE = 4096;
    private static final long MCU_BLOCK_CHUNK_DELAY_MS = 20;
    private static final int MCU_BEGIN_TIMEOUT_MS = 8000;
    private static final int MCU_WRITE_TIMEOUT_MS = 6000;
    private static final int MCU_CRC_TIMEOUT_MS = 8000;
    private static final long MCU_RESET_SETTLE_MS = 3000;
    private static final int MCU_PROBE_TIMEOUT_MS = 900;
    private static final int DIS_IAP_LENGTH = 128;
    private static final int TFT_IAP_LENGTH = 128;
    private static final int TFT_SMALL_PACKET_INTERVAL_MS = 10;
    private static final int DIS_BEGIN_TIMEOUT_MS = 3000;
    private static final int DIS_WRITE_TIMEOUT_MS = 5000;
    private static final int DIS_CRC_TIMEOUT_MS = 5000;
    private static final int TFT_BEGIN_TIMEOUT_MS = 5000;
    private static final int TFT_WRITE_TIMEOUT_MS = 5000;
    private static final int TFT_CRC_TIMEOUT_MS = 5000;
    private static final long IAP_GATT_CALLBACK_WAIT_MS = 250;
    private static final long IAP_RESET_SETTLE_MS = 1500;

    interface Listener {
        void onStatus(String message);

        void onLog(String message);

        void onIdentity(Identity identity);

        void onAuthenticated();

        void onDisconnected(String reason);
    }

    private static final UUID SERVICE_NORDIC = UUID.fromString(
            "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
    );
    private static final UUID TX_NORDIC = UUID.fromString(
            "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
    );
    private static final UUID RX_NORDIC = UUID.fromString(
            "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
    );
    private static final UUID SERVICE_NINEBOT = UUID.fromString(
            "6e400001-0000-0000-006e-696e65626f74"
    );
    private static final UUID TX_NINEBOT = UUID.fromString(
            "6e400002-0000-0000-006e-696e65626f74"
    );
    private static final UUID RX_NINEBOT = UUID.fromString(
            "6e400003-0000-0000-006e-696e65626f74"
    );
    private static final UUID CCCD = UUID.fromString(
            "00002902-0000-1000-8000-00805f9b34fb"
    );

    private final Context context;
    private final Listener listener;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final EncryptedNotificationBuffer receiveBuffer = new EncryptedNotificationBuffer();

    private volatile BluetoothGatt gatt;
    private BluetoothGattCharacteristic tx;
    private BluetoothGattCharacteristic rx;
    private NinebotEncryption2 encryption;
    private volatile int counter = 2;
    private volatile int highestReceived = -1;
    private volatile Pending pending;
    private volatile boolean authenticated;
    private volatile boolean writeInProgress;
    private volatile boolean assumeNoResponseCallbacksMissing;
    private String deviceName;
    private byte[] authParameter;
    private byte[] serialBytes;
    private String serial;
    private boolean savedKey;
    private volatile boolean otaInProgress;

    VehicleBleClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    synchronized void connect(BluetoothDevice device, String advertisedName) {
        disconnect("正在重新建立车辆连接", new IllegalStateException("Bluetooth connection replaced"), false);
        receiveBuffer.reset();
        counter = 2;
        highestReceived = -1;
        authenticated = false;
        writeInProgress = false;
        assumeNoResponseCallbacksMissing = false;
        deviceName = advertisedName;
        if (deviceName == null || deviceName.isEmpty()) {
            deviceName = device.getName();
        }
        if (deviceName == null || deviceName.isEmpty()) {
            fail("蓝牙广播名称不可用，无法派生 Encryption2 初始密钥");
            return;
        }
        listener.onLog(
                "selected_device_name=" + deviceName
                        + " address=" + maskAddress(device.getAddress())
        );
        listener.onStatus("正在建立 GATT 连接…");
        if (Build.VERSION.SDK_INT >= 23) {
            gatt = device.connectGatt(
                    context,
                    false,
                    gattCallback,
                    BluetoothDevice.TRANSPORT_LE
            );
        } else {
            gatt = device.connectGatt(context, false, gattCallback);
        }
    }

    boolean isAuthenticated() {
        return authenticated;
    }

    boolean isOtaInProgress() {
        return otaInProgress;
    }

    CompletableFuture<Void> startDisOta(
            byte[] firmware,
            OtaListener otaListener
    ) {
        if (!authenticated) {
            return failedVoid("车辆尚未完成 Encryption2 认证");
        }
        if (otaInProgress) {
            return failedVoid("已有固件刷写或 MCU 探测正在执行");
        }
        if (firmware == null || firmware.length == 0) {
            return failedVoid("DIS 固件为空");
        }

        otaInProgress = true;
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                runDisOta(firmware, otaListener);
                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            } finally {
                otaInProgress = false;
            }
        }, "mzmix-dis-ota");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    CompletableFuture<Void> startTftOta(
            byte[] firmware,
            OtaListener otaListener
    ) {
        if (!authenticated) {
            return failedVoid("车辆尚未完成 Encryption2 认证");
        }
        if (otaInProgress) {
            return failedVoid("已有固件操作正在执行");
        }
        if (firmware == null || firmware.length == 0) {
            return failedVoid("TFT 固件为空");
        }

        otaInProgress = true;
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                runTftOta(firmware, otaListener);
                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            } finally {
                otaInProgress = false;
            }
        }, "mzmix-tft-ota");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    /**
     * MCU 主控刷写。方案由调用方选择：
     * 机械师2 / 老平台 = MCU_MODE_MAXXIM（trans_mode=1，128 字节平铺）；
     * N370C / motor 平台 = MCU_MODE_N370C（translate_mode=2，4096 分块）；
     * MCU_MODE_AUTO 先试分块再回退平铺。
     */
    static final int MCU_MODE_AUTO = 0;
    static final int MCU_MODE_MAXXIM = 1;
    static final int MCU_MODE_N370C = 2;

    CompletableFuture<Void> startMcuOta(
            int boardId,
            byte[] firmware,
            int scheme,
            OtaListener otaListener
    ) {
        if (!authenticated) {
            return failedVoid("车辆尚未完成 Encryption2 认证");
        }
        if (otaInProgress) {
            return failedVoid("已有固件刷写或 MCU 探测正在执行");
        }
        if (firmware == null || firmware.length == 0) {
            return failedVoid("MCU 固件为空");
        }
        if (firmware.length < 1024) {
            return failedVoid("MCU 固件过小，疑似选错文件");
        }

        otaInProgress = true;
        CompletableFuture<Void> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                runMcuOta(boardId, firmware, scheme, otaListener);
                result.complete(null);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            } finally {
                otaInProgress = false;
            }
        }, "ninebot-mcu-ota");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    /** 逐个探测售后 App 使用的 MCU 逻辑地址，返回第一个回应的地址与版本/PN。 */
    CompletableFuture<McuProbe> probeMcu() {
        if (!authenticated) {
            return failedMcuProbe("车辆尚未完成 Encryption2 认证");
        }
        if (otaInProgress) {
            return failedMcuProbe("已有固件刷写或 MCU 探测正在执行");
        }

        otaInProgress = true;
        CompletableFuture<McuProbe> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                McuProbe found = null;
                for (int candidate : MCU_ADDRESS_CANDIDATES) {
                    byte[] version = tryReadRegister(candidate, MCU_VERSION_INDEX, 2);
                    if (version == null || version.length < 2) {
                        continue;
                    }
                    byte[] pn = tryReadRegister(candidate, MCU_PN_INDEX, 14);
                    found = new McuProbe(candidate, version, pn);
                    break;
                }
                result.complete(found);
            } catch (Throwable error) {
                result.completeExceptionally(error);
            } finally {
                otaInProgress = false;
            }
        }, "ninebot-mcu-probe");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    private CompletableFuture<McuProbe> failedMcuProbe(String message) {
        CompletableFuture<McuProbe> result = new CompletableFuture<>();
        result.completeExceptionally(new IllegalStateException(message));
        return result;
    }

    private byte[] tryReadRegister(int boardId, int index, int length) {
        byte[][] payloads = {new byte[]{(byte) length}, new byte[0]};
        for (byte[] payload : payloads) {
            try {
                Pending request = newPending(
                        frame -> frame.length >= 7
                                && frame[3] == (boardId & 0xFF)
                                && frame[4] == PROTOCOL2_BT_ID
                                && (frame[5] == CMD_READ || frame[5] == CMD_READ_ACK)
                                && ((frame[6] & 0xFF) == (index & 0xFF)
                                || (frame[6] & 0xFF) == 0),
                        MCU_PROBE_TIMEOUT_MS,
                        false,
                        false
                );
                sendEncryptedRequest(
                        buildBoardPlainFrame(boardId, CMD_READ, index, payload),
                        request
                );
                byte[] response = request.future.get();
                byte[] data = iapPayload(response);
                if (data.length > 0) {
                    return data;
                }
            } catch (Exception ignored) {
                // 该地址/该帧型无应答：继续尝试下一种
            }
        }
        return null;
    }

    private void runTftOta(byte[] firmware, OtaListener otaListener) throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        byte[] firmwareMd5 = md5.digest(firmware);
        int crc = calculateIapCrc(firmware);
        byte[] beginPayload = ByteBuffer.allocate(4 + firmwareMd5.length)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(firmware.length)
                .put(firmwareMd5)
                .array();

        otaListener.onStage(
                "TFT OTA：trans_mode=5，IAP BEGIN，size=" + firmware.length
        );
        byte[] beginResponse = sendBoardIapAndWait(
                TFT_BOARD_ID,
                CMD_IAP_BEGIN,
                0,
                beginPayload,
                TFT_BEGIN_TIMEOUT_MS,
                "TFT IAP BEGIN",
                -1
        );
        requireIapSuccess(beginResponse, "TFT IAP BEGIN");

        byte[] beginData = iapPayload(beginResponse);
        boolean newProtocol = beginData.length >= 3;
        int responsePacketCount = newProtocol ? readUnsignedShortLe(beginData, 1) : 0;
        int resumeIndex = 0;
        if (newProtocol && beginData.length >= 7 && (beginData[6] & 0x80) == 0) {
            resumeIndex = readIntLe(beginData, 3);
        }

        int packetCount = (firmware.length + TFT_IAP_LENGTH - 1) / TFT_IAP_LENGTH;
        int packetIndex = resumeIndex > 0 ? resumeIndex + 1 : 0;
        if (packetIndex < 0 || packetIndex > packetCount) {
            throw new IllegalStateException(
                    "TFT 断点索引非法：" + resumeIndex + "/" + packetCount
            );
        }
        otaListener.onStage(
                "TFT IAP BEGIN 成功；responsePackCount=" + responsePacketCount
                        + "，resumeIndex=" + resumeIndex
                        + "，共 " + packetCount + " 包"
        );

        int retryCount = 0;
        int lastPercent = -1;
        while (packetIndex < packetCount) {
            int offset = packetIndex * TFT_IAP_LENGTH;
            int length = Math.min(TFT_IAP_LENGTH, firmware.length - offset);
            byte[] chunk = Arrays.copyOfRange(firmware, offset, offset + length);
            boolean needResponse = !newProtocol
                    || responsePacketCount == 0
                    || (packetIndex + 1) % responsePacketCount == 0
                    || packetIndex == packetCount - 1;
            int indexField = !newProtocol
                    ? packetIndex & 0xFF
                    : responsePacketCount > 0 ? packetIndex % responsePacketCount : 0;

            int ackStatus = 0;
            int acknowledgedIndex = packetIndex;
            if (needResponse) {
                int minimumAckIndex = newProtocol && responsePacketCount > 0
                        ? Math.max(0, packetIndex - responsePacketCount + 1)
                        : packetIndex;
                byte[] response = sendBoardIapAndWait(
                        TFT_BOARD_ID,
                        CMD_IAP_WRITE,
                        indexField & 0xFF,
                        chunk,
                        TFT_WRITE_TIMEOUT_MS,
                        "TFT IAP WRITE " + packetIndex,
                        minimumAckIndex
                );
                ackStatus = response[6] & 0xFF;
                byte[] responseData = iapPayload(response);
                if (responseData.length >= 4) {
                    acknowledgedIndex = readIntLe(responseData, 0);
                }
            } else {
                sendBoardIapNoWait(
                        TFT_BOARD_ID,
                        CMD_IAP_WRITE,
                        indexField & 0xFF,
                        chunk
                );
            }

            if (ackStatus == 5 && retryCount < 3) {
                retryCount++;
                packetIndex = acknowledgedIndex >= 0 && acknowledgedIndex < packetCount
                        ? acknowledgedIndex + 1
                        : packetIndex + 1;
                otaListener.onStage(
                        "TFT 请求重传；已重试 " + retryCount
                                + "/3，从包 " + packetIndex + " 继续"
                );
                continue;
            }
            if (ackStatus != 0) {
                throw new IllegalStateException(
                        "TFT IAP WRITE 失败，status=" + ackStatus
                                + "，packet=" + packetIndex
                );
            }

            retryCount = 0;
            packetIndex++;
            int percent = Math.min(99, (int) (packetIndex * 100L / packetCount));
            if (percent != lastPercent || packetIndex == packetCount) {
                otaListener.onProgress(percent, packetIndex, packetCount);
                lastPercent = percent;
            }
            if (packetIndex < packetCount) {
                Thread.sleep(TFT_SMALL_PACKET_INTERVAL_MS);
            }
        }

        byte[] crcPayload = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(crc)
                .array();
        otaListener.onStage(
                "TFT 分包完成，发送 IAP CRC 0x" + String.format(Locale.US, "%08X", crc)
        );
        byte[] crcResponse = sendBoardIapAndWait(
                TFT_BOARD_ID,
                CMD_IAP_CRC,
                0,
                crcPayload,
                TFT_CRC_TIMEOUT_MS,
                "TFT IAP CRC",
                -1
        );
        requireIapSuccess(crcResponse, "TFT IAP CRC");

        otaListener.onStage("TFT IAP CRC 成功，发送 IAP RESET");
        sendBoardIapNoWait(TFT_BOARD_ID, CMD_IAP_RESET, 0, new byte[0]);
        Thread.sleep(IAP_RESET_SETTLE_MS);
        otaListener.onProgress(100, packetCount, packetCount);
        otaListener.onStage("TFT OTA 完成；若蓝牙断开，等待仪表重启");
    }

    private void runDisOta(byte[] firmware, OtaListener otaListener) throws Exception {
        int crc = calculateIapCrc(firmware);
        int packetCount = (firmware.length + DIS_IAP_LENGTH - 1) / DIS_IAP_LENGTH;
        otaListener.onStage(
                "DIS OTA：trans_mode=1，IAP BEGIN，size="
                        + firmware.length + "，packets=" + packetCount
        );

        byte[] beginPayload = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(firmware.length)
                .array();
        byte[] beginResponse = sendBoardIapAndWait(
                DIS_BOARD_ID,
                CMD_IAP_BEGIN,
                0,
                beginPayload,
                DIS_BEGIN_TIMEOUT_MS,
                "DIS IAP BEGIN",
                -1
        );
        requireIapSuccess(beginResponse, "DIS IAP BEGIN");

        int retryCount = 0;
        for (int packetIndex = 0; packetIndex < packetCount; packetIndex++) {
            int offset = packetIndex * DIS_IAP_LENGTH;
            int length = Math.min(DIS_IAP_LENGTH, firmware.length - offset);
            byte[] chunk = Arrays.copyOfRange(firmware, offset, offset + length);
            if (chunk.length < DIS_IAP_LENGTH) {
                chunk = Arrays.copyOf(chunk, DIS_IAP_LENGTH);
            }

            byte[] response = sendBoardIapAndWait(
                    DIS_BOARD_ID,
                    CMD_IAP_WRITE,
                    packetIndex & 0xFF,
                    chunk,
                    DIS_WRITE_TIMEOUT_MS,
                    "DIS IAP WRITE " + packetIndex,
                    -1
            );
            int status = response[6] & 0xFF;
            if (status == 5 && retryCount < 3) {
                retryCount++;
                packetIndex--;
                otaListener.onStage(
                        "DIS 请求重传，第 " + (packetIndex + 1)
                                + " 包，重试 " + retryCount + "/3"
                );
                continue;
            }
            if (status != 0) {
                throw new IllegalStateException(
                        "DIS IAP WRITE 失败，status=" + status
                                + "，packet=" + packetIndex
                );
            }

            retryCount = 0;
            int completed = packetIndex + 1;
            int percent = Math.min(99, (int) (completed * 100L / packetCount));
            otaListener.onProgress(percent, completed, packetCount);
        }

        otaListener.onStage("DIS 分包完成，发送 IAP CRC 0x"
                + String.format(Locale.US, "%08X", crc));
        byte[] crcPayload = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(crc)
                .array();
        byte[] crcResponse = sendBoardIapAndWait(
                DIS_BOARD_ID,
                CMD_IAP_CRC,
                0,
                crcPayload,
                DIS_CRC_TIMEOUT_MS,
                "DIS IAP CRC",
                -1
        );
        requireIapSuccess(crcResponse, "DIS IAP CRC");

        otaListener.onStage("DIS IAP CRC 成功，发送 IAP RESET");
        sendBoardIapNoWait(
                DIS_BOARD_ID,
                CMD_IAP_RESET,
                0,
                new byte[0]
        );
        Thread.sleep(IAP_RESET_SETTLE_MS);
        otaListener.onProgress(100, packetCount, packetCount);
        otaListener.onStage("DIS OTA 完成；若蓝牙断开，等待仪表重启");
    }

    private void runMcuOta(
            int boardId,
            byte[] firmware,
            int scheme,
            OtaListener otaListener
    ) throws Exception {
        // 售后 App 按设备类型选传输方式：机械师2 / 老平台走 trans_mode=1
        // （128 字节定长平铺）；N370C / motor 类走 translate_mode=2
        // （4096 字节分块）。两者包内布局不同，选错就会在 CRC 阶段被拒。
        int[] modes;
        if (scheme == MCU_MODE_MAXXIM) {
            modes = new int[]{MCU_TRANS_MODE_FLAT};
        } else if (scheme == MCU_MODE_N370C) {
            modes = new int[]{MCU_TRANS_MODE_BLOCK};
        } else {
            modes = new int[]{MCU_TRANS_MODE_BLOCK, MCU_TRANS_MODE_FLAT};
        }

        String lastFailure = null;
        for (int index = 0; index < modes.length; index++) {
            int mode = modes[index];
            try {
                runMcuOtaOnce(boardId, firmware, mode, otaListener);
                return;
            } catch (IllegalStateException error) {
                lastFailure = safeMessage(error);
                if (index + 1 < modes.length) {
                    otaListener.onStage(
                            "trans_mode=" + mode + " 未通过（" + lastFailure
                                    + "），换另一种布局重试"
                    );
                    Thread.sleep(1200);
                }
            }
        }
        throw new IllegalStateException(
                lastFailure == null ? "MCU OTA 失败" : lastFailure
        );
    }

    private void runMcuOtaOnce(
            int boardId,
            byte[] firmware,
            int mode,
            OtaListener otaListener
    ) throws Exception {
        otaListener.onStage(
                "MCU OTA：地址 0x" + String.format(Locale.US, "%02X", boardId)
                        + "，trans_mode=" + mode
                        + "，IAP BEGIN，size=" + firmware.length
        );

        byte[] beginPayload = ByteBuffer.allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(firmware.length)
                .array();
        byte[] beginResponse = sendBoardIapAndWait(
                boardId,
                CMD_IAP_BEGIN,
                0,
                beginPayload,
                MCU_BEGIN_TIMEOUT_MS,
                "MCU IAP BEGIN",
                -1,
                false
        );
        requireIapSuccess(beginResponse, "MCU IAP BEGIN");

        if (mode == MCU_TRANS_MODE_BLOCK) {
            writeMcuBlocks(boardId, firmware, otaListener);
        } else {
            writeMcuFlat(boardId, firmware, otaListener);
        }

        otaListener.onStage("MCU 分包完成，等待设备写入 flash…");
        // 售后 App 在最后一包与 CRC 之间固定等 1s，让 MCU 完成页编程
        Thread.sleep(1000);

        sendMcuCrc(boardId, firmware, otaListener);

        otaListener.onStage("MCU IAP CRC 成功，发送 IAP RESET（MCU 会自行重启）");
        sendBoardIapNoWait(boardId, CMD_IAP_RESET, 0, new byte[]{0});
        Thread.sleep(MCU_RESET_SETTLE_MS);
        otaListener.onProgress(100, firmware.length, firmware.length);
        otaListener.onStage("MCU OTA 完成；若蓝牙断开，等车辆重启后重连");
    }

    /** trans_mode=1：128 字节定长平铺，末包补零。 */
    private void writeMcuFlat(int boardId, byte[] firmware, OtaListener otaListener)
            throws Exception {
        int packetCount = (firmware.length + MCU_IAP_LENGTH - 1) / MCU_IAP_LENGTH;
        int retryCount = 0;
        for (int packetIndex = 0; packetIndex < packetCount; packetIndex++) {
            int offset = packetIndex * MCU_IAP_LENGTH;
            int length = Math.min(MCU_IAP_LENGTH, firmware.length - offset);
            byte[] chunk = Arrays.copyOfRange(firmware, offset, offset + length);
            if (chunk.length < MCU_IAP_LENGTH) {
                chunk = Arrays.copyOf(chunk, MCU_IAP_LENGTH);
            }

            byte[] response = sendBoardIapAndWait(
                    boardId,
                    CMD_IAP_WRITE,
                    packetIndex & 0xFF,
                    chunk,
                    MCU_WRITE_TIMEOUT_MS,
                    "MCU IAP WRITE " + packetIndex,
                    -1,
                    false
            );
            int status = response[6] & 0xFF;
            if (status == 5 && retryCount < 5) {
                retryCount++;
                packetIndex--;
                otaListener.onStage(
                        "MCU 请求重传，第 " + (packetIndex + 1)
                                + " 包，重试 " + retryCount + "/5"
                );
                continue;
            }
            if (status != 0) {
                throw new IllegalStateException(
                        "MCU IAP WRITE 失败，status=" + status
                                + "，packet=" + packetIndex
                );
            }

            retryCount = 0;
            int completed = packetIndex + 1;
            int percent = Math.min(99, (int) (completed * 100L / packetCount));
            otaListener.onProgress(percent, completed, packetCount);
        }
    }

    /**
     * trans_mode=2：按 4096 字节分块，块尾 2 字节 16 位补和。
     * 每块结构：[块号 u16 LE][数据 <=4096][~sum16 u16 LE]，再切成 128 字节子包，
     * 子包序号每块从 0 重新计数；块内非末包不等应答，末包等 ACK。
     */
    private void writeMcuBlocks(int boardId, byte[] firmware, OtaListener otaListener)
            throws Exception {
        int blockSize = MCU_BLOCK_SIZE;
        int blockCount = (firmware.length + blockSize - 1) / blockSize;
        for (int block = 0; block < blockCount; block++) {
            int offset = block * blockSize;
            int length = Math.min(blockSize, firmware.length - offset);

            byte[] payload = new byte[length + 4];
            payload[0] = (byte) (block & 0xFF);
            payload[1] = (byte) ((block >>> 8) & 0xFF);
            System.arraycopy(firmware, offset, payload, 2, length);
            int sum = 0;
            for (int index = 0; index < length; index++) {
                sum += firmware[offset + index] & 0xFF;
            }
            int blockCrc = (~sum) & 0xFFFF;
            payload[length + 2] = (byte) (blockCrc & 0xFF);
            payload[length + 3] = (byte) ((blockCrc >>> 8) & 0xFF);

            int chunkCount = (payload.length + MCU_IAP_LENGTH - 1) / MCU_IAP_LENGTH;
            for (int chunkIndex = 0; chunkIndex < chunkCount; chunkIndex++) {
                int chunkOffset = chunkIndex * MCU_IAP_LENGTH;
                int chunkLength = Math.min(MCU_IAP_LENGTH, payload.length - chunkOffset);
                byte[] chunk = Arrays.copyOfRange(
                        payload, chunkOffset, chunkOffset + chunkLength
                );
                boolean lastOfBlock = chunkOffset + chunkLength >= payload.length;
                if (lastOfBlock) {
                    byte[] response = sendBoardIapAndWait(
                            boardId,
                            CMD_IAP_WRITE,
                            chunkIndex & 0xFF,
                            chunk,
                            MCU_WRITE_TIMEOUT_MS,
                            "MCU IAP WRITE b" + block + "/c" + chunkIndex,
                            -1,
                            false
                    );
                    int status = response[6] & 0xFF;
                    if (status != 0) {
                        throw new IllegalStateException(
                                "MCU IAP WRITE 失败，status=" + status
                                        + "，block=" + block
                        );
                    }
                } else {
                    sendBoardIapNoWait(
                            boardId, CMD_IAP_WRITE, chunkIndex & 0xFF, chunk
                    );
                    Thread.sleep(MCU_BLOCK_CHUNK_DELAY_MS);
                }
            }

            int done = Math.min(firmware.length, offset + length);
            int percent = Math.min(99, (int) (done * 100L / firmware.length));
            otaListener.onProgress(percent, done, firmware.length);
        }
    }

    /** CRC 阶段：先发售后 App 的 32 位补和，被拒再试原和。 */
    private void sendMcuCrc(int boardId, byte[] firmware, OtaListener otaListener)
            throws Exception {
        int sum = 0;
        for (byte value : firmware) {
            sum += value & 0xFF;
        }
        int[] candidates = {~sum, sum};
        String[] labels = {"4B 补和 ~sum", "4B 原和 sum"};
        StringBuilder tried = new StringBuilder();
        for (int index = 0; index < candidates.length; index++) {
            byte[] crcPayload = ByteBuffer.allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(candidates[index])
                    .array();
            otaListener.onStage(
                    "MCU IAP CRC " + labels[index] + " → " + McuIdentity.hex(crcPayload)
            );
            int status;
            try {
                byte[] response = sendBoardIapAndWait(
                        boardId,
                        CMD_IAP_CRC,
                        0,
                        crcPayload,
                        MCU_CRC_TIMEOUT_MS,
                        "MCU IAP CRC(" + labels[index] + ")",
                        -1,
                        false
                );
                status = response == null || response.length < 7
                        ? -1 : (response[6] & 0xFF);
            } catch (Exception error) {
                status = -2;
            }
            tried.append(labels[index]).append("=").append(status).append(' ');
            if (status == 0) {
                otaListener.onStage("MCU IAP CRC 通过（" + labels[index] + "）");
                return;
            }
        }
        throw new IllegalStateException(
                "MCU IAP CRC 被设备拒绝：" + tried.toString().trim()
        );
    }

    private byte[] sendBoardIapAndWait(
            int boardId,
            int command,
            int index,
            byte[] data,
            int timeoutMs,
            String stage,
            int minimumAckIndex
    ) throws Exception {
        return sendBoardIapAndWait(
                boardId, command, index, data, timeoutMs, stage, minimumAckIndex, true
        );
    }

    /**
     * MCU 刷写使用软超时：目标地址写错时只让这一步失败，不断开 BLE，
     * 便于用户改地址后直接重试。
     */
    private byte[] sendBoardIapAndWait(
            int boardId,
            int command,
            int index,
            byte[] data,
            int timeoutMs,
            String stage,
            int minimumAckIndex,
            boolean disconnectOnTimeout
    ) throws Exception {
        Pending request = newPending(
                frame -> frame.length >= 7
                        && frame[3] == (boardId & 0xFF)
                        && frame[4] == PROTOCOL2_BT_ID
                        && isIapAckCommand(frame[5])
                        && isMatchingIapAck(frame, minimumAckIndex),
                timeoutMs,
                false,
                disconnectOnTimeout
        );
        try {
            sendEncryptedRequest(
                    buildIapPlainFrame(boardId, command, index, data),
                    request
            );
            return request.future.get();
        } catch (Exception error) {
            completeExceptionally(request, error);
            throw new IllegalStateException(stage + " 失败：" + safeMessage(error), error);
        }
    }

    private void sendBoardIapNoWait(
            int boardId,
            int command,
            int index,
            byte[] data
    ) throws Exception {
        sendEncryptedNoWait(
                buildIapPlainFrame(boardId, command, index, data),
                IAP_GATT_CALLBACK_WAIT_MS
        );
    }

    private static byte[] buildIapPlainFrame(
            int boardId,
            int command,
            int index,
            byte[] data
    ) {
        return buildBoardPlainFrame(boardId, command, index, data);
    }

    private static byte[] buildBoardPlainFrame(
            int boardId,
            int command,
            int index,
            byte[] data
    ) {
        if (data.length > 255) {
            throw new IllegalArgumentException("IAP 单包数据超过 255 字节");
        }
        return concat(
                new byte[]{
                        0x5A,
                        (byte) 0xA5,
                        (byte) data.length,
                        PROTOCOL2_BT_ID,
                        (byte) boardId,
                        (byte) command,
                        (byte) index
                },
                data
        );
    }

    private static boolean isIapAckCommand(int command) {
        return command >= CMD_IAP_BEGIN && command <= 11;
    }

    private static boolean isMatchingIapAck(byte[] frame, int minimumAckIndex) {
        if (minimumAckIndex < 0 || (frame[6] & 0xFF) != 0) {
            return true;
        }
        if (frame.length < 11) {
            return true;
        }
        return readIntLe(frame, 7) >= minimumAckIndex;
    }

    private static void requireIapSuccess(byte[] response, String stage) {
        if (response == null || response.length < 7) {
            throw new IllegalStateException(stage + " 应答过短");
        }
        int status = response[6] & 0xFF;
        if (status != 0) {
            throw new IllegalStateException(stage + " 被设备拒绝，status=" + status);
        }
    }

    private static byte[] iapPayload(byte[] response) {
        if (response == null || response.length <= 7) {
            return new byte[0];
        }
        return Arrays.copyOfRange(response, 7, response.length);
    }

    private static int calculateIapCrc(byte[] data) {
        int sum = 0;
        for (byte value : data) {
            sum += value & 0xFF;
        }
        return ~sum;
    }

    private static int readUnsignedShortLe(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static int readIntLe(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getInt();
    }

    private static String safeMessage(Throwable throwable) {
        Throwable value = throwable;
        while (value.getCause() != null) {
            value = value.getCause();
        }
        return value.getMessage() == null
                ? value.getClass().getSimpleName()
                : value.getMessage();
    }

    boolean hasSavedKey() {
        return savedKey;
    }

    String maskedSerial() {
        if (serial == null || serial.length() < 4) {
            return "****";
        }
        return "****" + serial.substring(serial.length() - 4);
    }

    synchronized void disconnect() {
        disconnect("已断开车辆连接");
    }

    private synchronized void disconnect(String reason) {
        disconnect(reason, new IllegalStateException("Bluetooth disconnected"));
    }

    private synchronized void disconnect(String reason, Throwable error) {
        disconnect(reason, error, true);
    }

    private synchronized void disconnect(String reason, Throwable error, boolean notifyListener) {
        authenticated = false;
        otaInProgress = false;
        writeInProgress = false;
        closeGatt();
        receiveBuffer.reset();
        Pending request = pending;
        pending = null;
        if (request != null) {
            if (request.timeout != null) request.timeout.cancel(false);
            request.future.completeExceptionally(error);
        }
        if (notifyListener) listener.onDisconnected(reason);
    }

    synchronized void close() {
        disconnect();
        scheduler.shutdownNow();
    }

    CompletableFuture<Identity> precomm() {
        Pending request = newPending(
                frame -> frame.length >= 37
                        && frame[3] == 0x04
                        && frame[5] == 0x5B,
                6000,
                true
        );
        try {
            sendInitial(hex("5AA5003E045B00"));
        } catch (Exception exception) {
            completeExceptionally(request, exception);
        }
        return request.future.thenApply(frame -> {
            savedKey = frame[6] != 0;
            authParameter = Arrays.copyOfRange(frame, 7, 23);
            serialBytes = Arrays.copyOfRange(frame, 23, 37);
            serial = new String(serialBytes, StandardCharsets.US_ASCII)
                    .replace("\0", "")
                    .trim()
                    .toUpperCase(Locale.US);
            if (!serial.matches("[A-Z0-9]{14}")) {
                throw new IllegalStateException("车辆未返回有效的 14 字节序列号");
            }
            Identity identity = new Identity(savedKey, authParameter.clone(), serialBytes.clone(), serial);
            listener.onIdentity(identity);
            return identity;
        });
    }

    CompletableFuture<Void> login(byte[] key16) {
        return precomm().thenCompose(identity -> {
            return login(identity, key16);
        });
    }

    CompletableFuture<Void> login(Identity identity, byte[] key16) {
        if (!identity.savedKey) {
            return failedVoid("车辆没有已保存的 BLE 密码，请先临时配对");
        }
        listener.onStatus("正在使用本机保存的密钥认证…");
        try {
            encryption.establish(key16, identity.authParameter);
            counter = 2;
            highestReceived = -1;
        } catch (Exception exception) {
            return failedVoid(exception.getMessage());
        }
        return authenticate(identity.serialBytes);
    }

    CompletableFuture<byte[]> pair() {
        return precomm().thenCompose(this::pair);
    }

    CompletableFuture<byte[]> pair(Identity identity) {
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        if (identity == null) {
            result.completeExceptionally(new IllegalStateException("vehicle identity is unavailable"));
            return result;
        }
        CompletableFuture<byte[]> chain = new CompletableFuture<>();
            scheduler.execute(() -> {
                byte[] secret = NinebotEncryption2.randomBytes(32);
                try {
                    encryption.establish(Arrays.copyOfRange(secret, 0, 16), identity.authParameter);
                    counter = 2;
                    highestReceived = -1;
                } catch (Exception exception) {
                    chain.completeExceptionally(exception);
                    return;
                }

                Runnable[] sendAuth = new Runnable[1];
                final int[] index = {0};
                sendAuth[0] = () -> {
                    if (index[0] >= 3) {
                        sendPairingRequest(identity, secret, chain);
                        return;
                    }
                    try {
                        sendEncryptedNoWait(concat(
                                hex("5AA50E3E045D00"),
                                identity.serialBytes
                        ));
                    } catch (Exception exception) {
                        chain.completeExceptionally(exception);
                        return;
                    }
                    index[0]++;
                    scheduler.schedule(sendAuth[0], 510, TimeUnit.MILLISECONDS);
                };
                listener.onStatus("正在准备临时配对…");
                sendAuth[0].run();
            });
        return chain;
    }

    private void sendPairingRequest(
            Identity identity,
            byte[] secret,
            CompletableFuture<byte[]> chain
    ) {
        try {
            encryption.establishPairing(identity.authParameter);
            highestReceived = -1;
        } catch (Exception exception) {
            chain.completeExceptionally(exception);
            return;
        }

        Pending request = newPending(
                frame -> frame.length >= 7
                        && frame[3] == 0x04
                        && frame[5] == 0x5C
                        && frame[6] != 0,
                60000,
                false
        );
        request.interim = frame -> {
            if (frame[6] == 0) {
                listener.onStatus("请在车辆按键上确认配对，最多等待 60 秒…");
            }
        };
        request.future.whenComplete((reply, error) -> {
            if (error != null) {
                chain.completeExceptionally(error);
                return;
            }
            if (reply[6] != 1) {
                chain.completeExceptionally(new IllegalStateException("车辆拒绝临时配对"));
                return;
            }
            try {
                encryption.establish(Arrays.copyOfRange(secret, 0, 16), identity.authParameter);
                authenticate(identity.serialBytes).whenComplete((unused, authError) -> {
                    if (authError != null) {
                        chain.completeExceptionally(authError);
                    } else {
                        chain.complete(Arrays.copyOfRange(secret, 0, 16));
                    }
                });
            } catch (Exception exception) {
                chain.completeExceptionally(exception);
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
        });
        try {
            sendEncryptedRequest(concat(hex("5AA5203E045C00"), secret), request);
            listener.onStatus("配对请求已发送，请在车辆按键上确认…");
        } catch (Exception exception) {
            completeExceptionally(request, exception);
        }
    }

    private CompletableFuture<Void> authenticate(byte[] vehicleSerialBytes) {
        Pending request = newPending(
                frame -> frame.length >= 7
                        && frame[3] == 0x04
                        && frame[5] == 0x5D,
                6000,
                false
        );
        try {
            sendEncryptedRequest(
                    concat(hex("5AA50E3E045D00"), vehicleSerialBytes),
                    request
            );
        } catch (Exception exception) {
            completeExceptionally(request, exception);
        }
        return request.future.thenAccept(frame -> {
            if (frame[6] != 1) {
                throw new IllegalStateException("车辆拒绝认证");
            }
            authenticated = true;
            listener.onAuthenticated();
        });
    }

    private synchronized Pending newPending(FramePredicate predicate, long timeoutMs, boolean initial) {
        return newPending(predicate, timeoutMs, initial, true);
    }

    /**
     * @param disconnectOnTimeout 售后 App 的探测命令不把超时当成链路故障；
     *                            false 时只让本次请求失败，保持 BLE 连接。
     */
    private synchronized Pending newPending(
            FramePredicate predicate,
            long timeoutMs,
            boolean initial,
            boolean disconnectOnTimeout
    ) {
        if (gatt == null || scheduler.isShutdown()) {
            throw new IllegalStateException("Bluetooth disconnected");
        }
        if (pending != null) {
            throw new IllegalStateException("上一条 BLE 请求尚未完成");
        }
        Pending request = new Pending(predicate, initial, gatt);
        pending = request;
        request.timeout = scheduler.schedule(() -> {
            synchronized (VehicleBleClient.this) {
                if (pending != request) {
                    return;
                }
                if (!disconnectOnTimeout) {
                    pending = null;
                    request.future.completeExceptionally(
                            new TimeoutException("车辆无应答（探测器超时）")
                    );
                    return;
                }
                listener.onLog("车辆响应超时，已断开连接");
                disconnect("车辆响应超时，已断开连接",
                        new TimeoutException("车辆响应超时；连接已停止以确保状态确定"));
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
        return request;
    }

    private void sendInitial(byte[] plain) throws Exception {
        writeWire(encryption.encryptInitial(plain));
    }

    private void sendEncryptedNoWait(byte[] plain) throws Exception {
        sendEncryptedNoWait(plain, 1500);
    }

    private void sendEncryptedNoWait(byte[] plain, long gattCallbackWaitMs)
            throws Exception {
        int requestCounter = nextCounter();
        writeWire(encryption.encryptFrame(requestCounter, plain), gattCallbackWaitMs);
    }

    private void sendEncryptedRequest(byte[] plain, Pending request) throws Exception {
        byte[] wire;
        synchronized (this) {
            if (pending != request || request.future.isDone() || gatt != request.connection) {
                throw new IllegalStateException("Bluetooth request belongs to a stopped connection");
            }
            int requestCounter = nextCounter();
            request.requestCounter = requestCounter;
            wire = encryption.encryptFrame(requestCounter, plain);
        }
        writeWire(wire, 1500, request.connection);
    }

    private int nextCounter() {
        int value = counter++;
        if (value > 0xFFFF) {
            throw new IllegalStateException("Encryption2 counter exhausted");
        }
        return value;
    }

    private void writeWire(byte[] wire) {
        writeWire(wire, 1500);
    }

    private void writeWire(byte[] wire, long callbackWaitMs) {
        BluetoothGatt expectedGatt = gatt;
        writeWire(wire, callbackWaitMs, expectedGatt);
    }

    private void writeWire(byte[] wire, long callbackWaitMs, BluetoothGatt expectedGatt) {
        final BluetoothGattCharacteristic channel;
        synchronized (this) {
            if (tx == null || expectedGatt == null || expectedGatt != gatt) {
                throw new IllegalStateException("Bluetooth write channel is unavailable");
            }
            channel = tx;
        }
        int writeType =
                (channel.getProperties()
                        & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                        ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        boolean noResponse =
                writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        long effectiveWaitMs = noResponse && assumeNoResponseCallbacksMissing
                ? 0
                : callbackWaitMs;
        long deadline = System.currentTimeMillis() + effectiveWaitMs;
        while (writeInProgress && expectedGatt == gatt && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (this) {
            if (expectedGatt != gatt || channel != tx) {
                throw new IllegalStateException("Bluetooth connection changed before write");
            }
            if (writeInProgress) {
                // Some Android controllers omit callbacks for write-without-response.
                writeInProgress = false;
                if (noResponse) assumeNoResponseCallbacksMissing = true;
            }
            channel.setWriteType(writeType);
            channel.setValue(wire);
            writeInProgress = true;
            if (!expectedGatt.writeCharacteristic(channel)) {
                writeInProgress = false;
                throw new IllegalStateException("Android rejected the Bluetooth write");
            }
        }
    }

    private void enableNotifications() {
        if (gatt == null || rx == null) {
            fail("车辆通知通道不可用");
            return;
        }
        if (!gatt.setCharacteristicNotification(rx, true)) {
            fail("无法启用车辆通知");
            return;
        }
        BluetoothGattDescriptor descriptor = rx.getDescriptor(CCCD);
        if (descriptor == null) {
            fail("车辆通知描述符缺失");
            return;
        }
        boolean indicationOnly =
                (rx.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                        && (rx.getProperties()
                        & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
        descriptor.setValue(
                indicationOnly
                        ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        );
        writeInProgress = true;
        if (!gatt.writeDescriptor(descriptor)) {
            writeInProgress = false;
            fail("无法写入通知描述符");
        }
    }

    private void startHandshake() {
        final BluetoothGatt handshakeGatt = gatt;
        try {
            encryption = new NinebotEncryption2(deviceName);
        } catch (Exception exception) {
            fail("Encryption2 初始化失败: " + exception.getMessage());
            return;
        }
        listener.onStatus("蓝牙通道已连接，正在识别车辆…");
        precomm().whenComplete((identity, error) -> {
            synchronized (VehicleBleClient.this) {
                if (error != null && handshakeGatt != null && handshakeGatt == gatt) {
                    fail(error.getMessage());
                }
            }
        });
    }

    private void handleNotification(byte[] value) {
        try {
            for (byte[] wire : receiveBuffer.append(value)) dispatchFrame(wire);
        } catch (Exception exception) {
            fail("处理车辆通知失败: " + exception.getMessage());
        }
    }

    private void dispatchFrame(byte[] wire) throws Exception {
        Pending request = pending;
        if (request == null) {
            return;
        }
        byte[] plain;
        if (request.initial) {
            plain = encryption.decryptInitial(wire);
        } else {
            NinebotEncryption2.DecryptedFrame decoded = encryption.decryptFrame(wire);
            if (!decoded.valid) {
                throw new SecurityException("车辆响应 MAC 校验失败");
            }
            if (decoded.counter <= highestReceived) {
                return;
            }
            highestReceived = decoded.counter;
            counter = Math.max(counter, decoded.counter + 1);
            plain = decoded.plain;
        }
        if (plain.length < 7 || plain.length != (plain[2] & 0xFF) + 7) {
            throw new IllegalStateException("车辆响应长度字段不一致");
        }
        if (request.predicate.matches(plain)) {
            pending = null;
            request.timeout.cancel(false);
            request.future.complete(plain);
        } else if (request.interim != null) {
            request.interim.accept(plain);
        }
    }

    private synchronized void completeExceptionally(Pending request, Throwable throwable) {
        if (pending == request) {
            pending = null;
        }
        request.timeout.cancel(false);
        request.future.completeExceptionally(throwable);
    }

    private CompletableFuture<Void> failedVoid(String message) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        future.completeExceptionally(new IllegalStateException(message));
        return future;
    }

    private synchronized void fail(String message) {
        listener.onLog(message);
        disconnect(message);
    }

    private synchronized void closeGatt() {
        BluetoothGatt oldGatt = gatt;
        gatt = null;
        tx = null;
        rx = null;
        if (oldGatt != null) {
            try {
                oldGatt.disconnect();
            } catch (Exception ignored) {
            }
            try {
                oldGatt.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onCharacteristicWrite(
                BluetoothGatt callbackGatt,
                BluetoothGattCharacteristic characteristic,
                int status
        ) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                writeInProgress = false;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onLog("GATT write status=" + status);
                }
            }
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt callbackGatt, int status, int newState) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    listener.onStatus("GATT 已连接，正在协商 MTU…");
                    if (!callbackGatt.requestMtu(517)) {
                        callbackGatt.discoverServices();
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    disconnect("车辆蓝牙已断开");
                } else if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("GATT 连接失败，status=" + status);
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt callbackGatt, int mtu, int status) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                listener.onLog("MTU=" + mtu + " status=" + status);
                callbackGatt.discoverServices();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt callbackGatt, int status) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("服务发现失败，status=" + status);
                    return;
                }
                BluetoothGattService service = callbackGatt.getService(SERVICE_NORDIC);
                UUID txUuid = TX_NORDIC;
                UUID rxUuid = RX_NORDIC;
                if (service == null) {
                    service = callbackGatt.getService(SERVICE_NINEBOT);
                    txUuid = TX_NINEBOT;
                    rxUuid = RX_NINEBOT;
                }
                if (service == null) {
                    logGattInventory(callbackGatt);
                    fail("该设备没有官方 Ninebot GATT 服务；可能是选错 BLE 设备，未发送握手");
                    return;
                } else {
                    listener.onLog("匹配 Ninebot service=" + service.getUuid());
                    tx = service.getCharacteristic(txUuid);
                    rx = service.getCharacteristic(rxUuid);
                }
                if (tx == null || rx == null) {
                    logGattInventory(callbackGatt);
                    fail("Ninebot GATT 服务存在，但没有预期的写入/通知特征");
                    return;
                }
                listener.onLog(
                        String.format(
                                Locale.US,
                                "tx_properties=0x%02x rx_properties=0x%02x",
                                tx.getProperties(),
                                rx.getProperties()
                        )
                );
                enableNotifications();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt callbackGatt, BluetoothGattDescriptor descriptor, int status) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                writeInProgress = false;
                if (status == BluetoothGatt.GATT_SUCCESS && CCCD.equals(descriptor.getUuid())) {
                    startHandshake();
                } else {
                    fail("启用车辆通知失败，status=" + status);
                }
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt callbackGatt, BluetoothGattCharacteristic characteristic) {
            synchronized (VehicleBleClient.this) {
                if (callbackGatt != gatt) return;
                if (RX_NORDIC.equals(characteristic.getUuid())
                        || RX_NINEBOT.equals(characteristic.getUuid())) {
                    handleNotification(characteristic.getValue());
                }
            }
        }
    };

    private void logGattInventory(BluetoothGatt callbackGatt) {
        int serviceIndex = 0;
        for (BluetoothGattService service : callbackGatt.getServices()) {
            serviceIndex++;
            listener.onLog(
                    "GATT service[" + serviceIndex + "] " + service.getUuid()
            );
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                listener.onLog(
                        String.format(
                                Locale.US,
                                "  char %s properties=0x%02x",
                                characteristic.getUuid(),
                                characteristic.getProperties()
                        )
                );
            }
        }
    }

    static final class Identity {
        final boolean savedKey;
        final byte[] authParameter;
        final byte[] serialBytes;
        final String serial;

        Identity(boolean savedKey, byte[] authParameter, byte[] serialBytes, String serial) {
            this.savedKey = savedKey;
            this.authParameter = authParameter;
            this.serialBytes = serialBytes;
            this.serial = serial;
        }
    }

    static final class McuProbe {
        final int boardId;
        final byte[] versionRaw;
        final byte[] pnRaw;

        McuProbe(int boardId, byte[] versionRaw, byte[] pnRaw) {
            this.boardId = boardId;
            this.versionRaw = versionRaw == null ? new byte[0] : versionRaw;
            this.pnRaw = pnRaw == null ? new byte[0] : pnRaw;
        }
    }

    private static final class Pending {
        final FramePredicate predicate;
        final boolean initial;
        final BluetoothGatt connection;
        final CompletableFuture<byte[]> future = new CompletableFuture<>();
        ScheduledFuture<?> timeout;
        JavaConsumer<byte[]> interim;
        int requestCounter;

        Pending(FramePredicate predicate, boolean initial, BluetoothGatt connection) {
            this.predicate = predicate;
            this.initial = initial;
            this.connection = connection;
        }
    }

    @FunctionalInterface
    private interface FramePredicate {
        boolean matches(byte[] frame);
    }

    @FunctionalInterface
    private interface JavaConsumer<T> {
        void accept(T value);
    }

    private static byte[] concat(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static byte[] hex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int index = 0; index < result.length; index++) {
            result[index] = (byte) Integer.parseInt(
                    value.substring(index * 2, index * 2 + 2),
                    16
            );
        }
        return result;
    }

    private static String maskAddress(String address) {
        if (address == null || address.length() < 5) {
            return "****";
        }
        return "****" + address.substring(address.length() - 5);
    }
}
