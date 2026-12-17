# 九号调试

面向 Ninebot 车辆调试的 Android BLE 工具：Encryption2 认证、DIS / TFT / MCU 的
IAP 刷写、常用诊断与灯光寄存器设置。

应用**完全离线**，**不内置任何固件**：所有固件均由用户通过系统文件选择器自备。

> 本仓库只包含应用源码。固件镜像、APK、签名密钥、抓包与日志都不入库。

## 支持范围

- 扫描 Ninebot BLE 广播，并支持无过滤扫描。
- 根据车辆 SN 前四位显示车型名称和代号。
- Encryption2 身份读取与临时配对认证。
- **本地固件**：从系统文件选择器加载 DIS / TFT `.bin` 镜像后写入，不限制文件大小。
- **MCU 主控**：从系统文件选择器加载 MCU `.bin` 镜像，按售后 App 的 IAP 引擎刷写。
- MCU 目标地址可在 `0x02 / 0x20 / 0x21` 之间切换，也可一键探测。
- 探测会读取 `0x28`（版本）与 `0x10`（料号），自动锁定应答地址。
- 料号支持 7-bit 紧凑编码与 ASCII 两种格式；版本显示为 `V4.3.7 (0x437)`。
- 所有固件写入均需要两次独立确认。
- 刷写进度显示剩余时间估算，并根据实际包速率动态修正。
- 应用启动时显示固件写入免责声明。
- 灯光设置：P 档灯、行车灯、功率诊断与功率爆闪（运行时寄存器写入）。
- 设置和贡献人员使用独立页面。

## 刷写协议

```text
DIS 板 0x01   trans_mode=1  128 字节定长帧
TFT 板 0x23   trans_mode=5  128 字节 + MD5 头，断点续传
MCU 板 0x02 / 0x20 / 0x21   128 字节定长帧，末包补零
```

通用 IAP 时序（与售后 App 一致）：

```text
BEGIN  cmd 7  idx 0   4 字节小端文件长度（trans_mode=3 时追加 16 字节 MD5）
WRITE  cmd 8  idx N   128 字节定长帧，逐包等待应答
CRC    cmd 9  idx 0   补和校验（DIS 32 位；MCU 只写 16 位补和）
RESET  cmd 10 idx 0   data [00]，部件自行重启
```

MCU 在售后配置里 `reset=true`，收到 RESET 后自行重启，刷完蓝牙掉线属正常现象。

## 车型表

车型表位于：

```text
app/src/main/java/com/reawork/tftpatcher/VehicleModelCatalog.java
```

扫描时车辆广播名通常是 SN，例如 `0WDAB2422J3513`。车型表使用前四位
`0WDA` 匹配 `MzMIX 2024`。同一代号对应多个车型时合并显示。

## 当前版本

```text
versionCode 73
versionName 2.9.1
```

## 不包含的内容

- 任何固件镜像（`app/src/main/assets/` 不再有 `.bin`）。
- APK、AAB 和 Gradle 构建缓存。
- Android KeyStore、签名密钥及 `keystore.properties`。
- BLE 抓包、车辆序列号、日志和个人数据。

## 构建

环境：

- JDK 17
- Android SDK 34
- Gradle 8.7

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleDebug
```

Windows：

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
.\gradlew.bat assembleDebug
```

Debug APK 输出到：

```text
app/build/outputs/apk/debug/app-debug.apk
```

## 发布签名

仓库不包含签名密钥。发布签名可通过根目录下不提交的
`keystore.properties` 配置：

```properties
storeFile=/absolute/path/to/release.jks
storePassword=change-me
keyAlias=release
keyPassword=change-me
```

不要将 `.jks`、`.keystore` 或密码提交到 Git。

## 源码结构

```text
app/src/main/java/com/reawork/tftpatcher/
  VehicleHandshakeActivity.java  扫描、认证、本地固件 / MCU / 灯光操作
  VehicleBleClient.java          GATT、协议帧、DIS/TFT/MCU IAP
  McuIdentity.java               MCU 版本与 7-bit 料号解析
  NinebotEncryption2.java        Encryption2 会话加密
  PairingKeyStore.java           Android KeyStore 本地密钥保存
  SplashActivity.java            启动页（无联网检查）
  ColorWheelView.java            RGB 色轮控件
```

## 安全说明

固件写入会影响车辆设备。刷写前请确认目标板 ID、车型、料号与固件版本一致：

- DIS / TFT 刷错通常还能通过 BLE 重刷；
- MCU 刷坏无法用 BLE 恢复，需要拆机重烧；
- 刷写期间保持车辆上电，不要锁车或断开蓝牙。

## 许可证

本仓库整体按 GNU GPL-3.0 发布，完整协议见根目录的 `LICENSE`。
迁移自 NinebotDebug 的原始代码由 ReaWork 按 MIT 许可发布；原作者版权声明及
MIT 许可文本保存在 `LICENSES/NinebotDebug-MIT.txt`，继续保留其 MIT 许可与归属声明。
