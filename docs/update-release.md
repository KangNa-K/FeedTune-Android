# FeedTune Android 发布流程

公开更新仓库为 `KangNa-K/FeedTune-Android-updates`，默认分支 `main`。仓库用于已签名 APK、更新说明和 `update/version.json`。签名密钥、签名配置及私有诊断文件由发布者保管。

应用固定更新地址，无需用户配置：

`https://raw.githubusercontent.com/KangNa-K/FeedTune-Android-updates/main/update/version.json`

## 签名与构建

Release 使用专用 FeedTune 签名，Gradle 默认从 `~/.android-keys/feedtune/keystore.properties` 读取。可用 `-Pfeedtune.signingProperties=/absolute/private/path/keystore.properties` 指定另一处私有配置文件。

配置项为 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。Release 启用 R8 和资源裁剪。正式 APK 须使用既有发布证书签名。

首次正式发布为 0.2.0（versionCode 2）。后续版本需同时检查 Gradle 版本及远端更新清单，递增 versionCode；不得覆盖已发布资产。正式签名与前期 Debug 签名不同，旧 Debug 版本不能直接通过应用内更新覆盖为正式版。更换签名前必须考虑本地资料保留。

使用 JDK 17 和项目指定的 Android SDK、NDK 与 CMake。并发开发时，在独立的源码检出目录中构建正式包。

## 发布顺序

1. 阅读当前版本、签名配置、远端 Release 和更新 JSON，确定本轮内容并准备用户可见的更新说明。
2. 运行相关单元测试、Release Lint 和 `:app:assembleRelease`。修改 R8 配置时，核验 JNI 与 Room 所需类，并检查压缩包运行情况。
3. 使用 AAPT / APK Analyzer 核验包名、版本、SDK、ABI；使用 apksigner 核验签名与历史正式版一致，记录最终大小、SHA256 和证书 SHA256。
4. 在公开更新仓库创建 `release-X.Y.Z` 草稿，上传 `FeedTune-X.Y.Z.apk`，下载草稿资产核验实际字节和签名。
5. 将草稿公开，匿名下载公开资产，再次核验大小、SHA256 和签名。优先使用数值资产 API URL，客户端会发送 `Accept: application/octet-stream`。
6. 最后发布 `update/version.json`，字段为 `versionCode`、`versionName`、`apkUrl`、`sha256`、`size`、`minSdk`、`notes`。`apkUrl` 使用已验证的不可变资产 URL。写前检查最新文件 SHA，指定 `main`，防止覆盖并发更新。
7. 读取实际 raw JSON 地址，逐项与已发布 APK 比较；同步本地 `update/version.json`。

发布者按版本归档发布记录、R8 mapping 和核验文件。中断后先检查记录和远端状态，再复用已验证产物。

首次安装、ADB 覆盖安装、公开下载校验和应用内更新安装是不同验收范围，发布记录须分别说明。
