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

## 发布 GitHub Release

Android CI 在推送版本标签（`v*`）时，会构建 `assembleDebug` 并创建对应的 GitHub Release，附上 `app-debug.apk`。普通分支推送、PR 和手动运行只执行构建，不会创建 Release。

更新 `app/build.gradle` 中的 `versionName` / `versionCode` 和 `CHANGELOG.md` 后，推送与版本号一致的标签：

```bash
git tag v<versionName>
git push origin v<versionName>
```

Release 附件是由 Android Gradle 插件自动签名的 debug APK，不需要仓库中的发布签名密钥。
