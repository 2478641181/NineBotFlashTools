# GitHub publishing checklist

## Commit to the source repository

```text
.github/workflows/android.yml
.gitattributes
.gitignore
CHANGELOG.md
LICENSE
PUBLISHING.md
README.md
THIRD_PARTY_NOTICES.md
build.gradle
settings.gradle
gradle.properties
gradlew
gradlew.bat
gradle/wrapper/gradle-wrapper.jar
gradle/wrapper/gradle-wrapper.properties
app/build.gradle
app/proguard-rules.pro
app/src/main/AndroidManifest.xml
app/src/main/assets/README.md
app/src/main/assets/vehicle_models.json
app/src/main/java/**
app/src/main/res/**
```

## Do not commit

```text
app/src/main/assets/*.bin
*.apk
*.aab
local.properties
keystore.properties
secrets.properties
*.jks
*.keystore
.gradle/
**/build/
hs_err_pid*.log
replay_pid*.log
captures/
```

## 固件策略

自 2.9.1 起仓库不再内置任何固件镜像：

- `app/src/main/assets/` 只保留 `README.md` 与车型表 `vehicle_models.json`；
- DIS / TFT / MCU 固件由用户在应用内通过系统文件选择器自备；
- 发布内容不包含厂商镜像，也不再维护推荐固件的 SHA-256 清单。

发布前检查：

```bash
git ls-files app/src/main/assets   # 应只有 README.md 与 vehicle_models.json
./gradlew assembleDebug            # Android CI 也会跑这一步
```

## 签名（固定 release 密钥）

CI 不再使用每次全新 runner 随机生成的 debug 密钥，改为从仓库 secret 解码一个固定的 release keystore，因此每次构建出来的 APK 签名一致，可以直接覆盖安装、保留应用本地数据。

仓库 secret（Settings → Secrets and variables → Actions）：

| Secret | 值 |
| --- | --- |
| `KEYSTORE_BASE64` | `app/trace-release.jks` 的 Base64 |
| `KEYSTORE_PASSWORD` | keystore 口令 |
| `KEY_ALIAS` | `trace` |
| `KEY_PASSWORD` | key 口令 |

生成 keystore 与上传 secret：

```bash
keytool -genkeypair -v -keystore app/trace-release.jks -alias trace \
  -keyalg RSA -keysize 2048 -validity 10950 \
  -storepass <STORE_PW> -keypass <KEY_PW> -dname "CN=Trace debug,O=TraceDebug,C=CN"

base64 -w0 app/trace-release.jks > ks.b64   # macOS/Windows 用 base64 / [Convert]::ToBase64String
gh secret set KEYSTORE_BASE64 --repo <owner>/<repo> < ks.b64
gh secret set KEYSTORE_PASSWORD --repo <owner>/<repo> --body "<STORE_PW>"
gh secret set KEY_ALIAS --repo <owner>/<repo> --body trace
gh secret set KEY_PASSWORD --repo <owner>/<repo> --body "<KEY_PW>"
```

本地构建用 `keystore.properties`（已被 gitignore）：

```properties
storeFile=app/trace-release.jks
storePassword=<STORE_PW>
keyAlias=trace
keyPassword=<KEY_PW>
```

**`app/trace-release.jks` 必须离线备份。** 丢失后无法再发布可覆盖升级的版本，只能换包名或以新应用重新发布。secret 缺失时工作流回退 `assembleDebug` 并在日志中打 warning。

## 发布 GitHub Release

Android CI 在推送版本标签（`v*`）时，会构建 `assembleRelease`（未配置签名 secret 时回退 `assembleDebug`），校验签名，并创建对应的 GitHub Release，附上 `trace-debug-<tag>.apk`。普通分支推送、PR 和手动运行只执行构建，不会创建 Release。

更新 `app/build.gradle` 中的 `versionName` / `versionCode` 和 `CHANGELOG.md` 后，推送与版本号一致的标签：

```bash
git tag v<versionName>
git push origin v<versionName>
```

Release 附件由固定的 release keystore 签名，指纹恒定，可直接覆盖升级。
