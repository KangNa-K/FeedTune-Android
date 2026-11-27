# FeedTune Android

FeedTune 的 Android 安装包与应用内更新清单。

支持 RSS/Atom、B 站公开频道和小宇宙公开链接订阅，提供播客、音乐、有声书资料库，以及收藏、播放进度、下载和浅色/深色主题。

## 下载

请从 [最新版本](https://github.com/KangNa-K/FeedTune-Android-updates/releases/latest) 下载已签名的 APK。支持 Android 8.0 及以上，安装包包含 arm64-v8a、armeabi-v7a、x86_64 架构。

后续可在应用内的“设置 → 关于”检查更新。

首个公开版本使用 FeedTune 专用正式签名；前期 Debug 安装包采用不同签名，不能直接覆盖安装。保留本地资料后再处理版本迁移。

## 更新源

应用内预置的更新清单：

[update/version.json](https://raw.githubusercontent.com/KangNa-K/FeedTune-Android-updates/main/update/version.json)

更新安装包会核验大小、SHA256、包名、版本与签名，再由 Android 系统确认安装。

此仓库用于分发签名安装包和更新信息。
