# Trace debug

面向 Ninebot 车辆的 Android BLE 固件刷写工具：Encryption2 认证，DIS / TFT / MCU 三块板的 IAP 写入。

应用**不内置任何固件**：所有固件均由用户通过系统文件选择器自备。联网仅用于同步公开 Gist 中的车型表和上报车型识别 Issue；上报需要 Token，未配置时只是不上报。

> 本仓库只包含应用源码。固件镜像、APK、签名密钥、抓包与日志都不入库。

## 功能

- 扫描 Ninebot BLE 广播，按 SN 前四位显示车型；车型表来自公开 Gist，启动时自动同步最新版本，APK 内置一份作离线兜底。
- 用户选择连接疑似车型设备后，若 SN 前 4 位在车型表中查不到，自动在仓库创建「车型识别 · 未知车型」Issue（含代号、完整 SN、信号强度）；已识别的车型不上报，同一 SN 只上报一次。
- Encryption2 身份读取、临时配对认证；本机保存过的密钥可自动认证。
- **DIS 仪表（0x01）**：本地 `.bin` 镜像，128 字节定长帧。
- **TFT 仪表（0x23）**：本地 `.bin` 镜像，128 字节 + MD5 头，支持断点续传。
- **MCU 主控（0x02 / 0x20 / 0x21）**：本地 `.bin` 镜像，按售后 App 的 IAP 引擎刷写。
  - 目标地址可分段选择，也可一键探测（读取 `0x28` 版本与 `0x10` 料号后自动锁定）。
  - 刷写方案可选：自动 / 机械师2 · 128B 平铺 / N370C · 4096 分块。
- 所有固件写入均需要两次确认；刷写进度显示剩余时间估算。
- 首次启动显示免责声明。

## 刷写协议

```text
DIS 板 0x01   trans_mode=1  128 字节定长帧
TFT 板 0x23   trans_mode=5  128 字节 + MD5 头，断点续传
MCU 板 0x02 / 0x20 / 0x21   128 字节定长帧（末包补零）或 4096 分块
```

通用 IAP 时序（与售后 App 一致）：

```text
BEGIN  cmd 7  idx 0   4 字节小端文件长度（trans_mode=3 时追加 16 字节 MD5）
WRITE  cmd 8  idx N   128 字节定长帧，逐包等待应答
CRC    cmd 9  idx 0   补和校验（DIS / MCU 32 位；TFT 同 DIS）
RESET  cmd 10 idx 0   data [00]，部件自行重启
```

MCU 在售后配置里 `reset=true`，收到 RESET 后自行重启，刷完蓝牙掉线属正常现象。

## 车型表

车型表的线上版本在公开 Gist：<https://gist.github.com/2478641181/941f502f04ea057362930dd0162a2d7f>，raw 地址写在 `app/build.gradle` 的 `GITHUB_CATALOG_URL`。
`app/src/main/assets/vehicle_models.json` 是随 APK 打包的离线兜底副本，格式相同：

`json
{ "version": 1, "updated": "2026-12-18",
  "models": [ { "code": "0WDA", "name": "MzMIX 2024" } ] }
`

使用广播名（通常是 SN，例如 `0WDAB2422J3513`）的前四位匹配车型；同一代号可对应多条记录，显示时合并。
修改线上车型表：编辑 Gist 里的文件即可，已安装的 App 下次启动自动更新；同时更新仓库内的兜底副本。

## GitHub Token

Token 只用于上报 Issue（访问私有仓库），需要细粒度 Token，只对该仓库授予 **Issues: Read and write**：

- 本地构建：在根目录创建不提交的 `secrets.properties`，写入 `githubToken=github_pat_...`。
- GitHub Actions：在仓库 Settings → Secrets 中添加 `ISSUE_TOKEN`。
## 构建

环境：JDK 17、Android SDK 34、Gradle 8.7。

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$env:ANDROID_HOME = "C:\path\to\android-sdk"
.\gradlew.bat assembleDebug
```

Debug APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。

## 发布

推送 `v*` 标签时，GitHub Actions 自动构建 debug APK 并创建 Release。发布签名可通过根目录下不提交的
`keystore.properties` 配置，详见 `PUBLISHING.md`。不要将 `.jks`、`.keystore` 或密码提交到 Git。

## 源码结构

```text
app/src/main/java/com/tracedebug/
  MainActivity.java             扫描、认证、DIS / TFT / MCU 刷写界面，车型同步与上报
  GitHubBridge.java             GitHub API：拉取车型表、创建车型识别 Issue
  VehicleBleClient.java         GATT、协议帧、DIS/TFT/MCU IAP、MCU 探测
  McuIdentity.java              MCU 版本与 7-bit 料号解析
  NinebotEncryption2.java       Encryption2 会话加密
  PairingKeyStore.java          Android KeyStore 本地密钥保存
  SplashActivity.java           启动页
  VehicleModelCatalog.java      车型表加载与匹配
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
