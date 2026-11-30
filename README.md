# FeedTune Android

FeedTune 是原生 Android 音频播放器，支持 RSS 播客、音乐和有声书。项目使用 Kotlin、Jetpack Compose、Room 和 Media3，支持 Android 8.0 及以上版本。功能与跨平台兼容性见 [功能对齐记录](docs/FEATURE_PARITY.md)。

正式安装包和更新说明见 [GitHub Releases](https://github.com/KangNa-K/FeedTune-Android-updates/releases/latest)。

**当前实现**

- RSS/Atom 音频订阅导入，流式 XML 解析、单源手动刷新、ETag/Last-Modified、删除订阅。
- OPML 批量订阅最多同时处理 4 个来源。支持标准 RSS/Atom、小宇宙公开节目页、B 站 UP 主空间、网易云公开电台/歌单；iOS 目录备份或 ZIP 手动迁入。先校验和预览，再确认；采用补充式合并，本机删除、收藏和播放进度优先。规则与格式限制见 [资料库迁入说明](docs/LIBRARY_TRANSFER.md)。
- B 站与小宇宙频道显示来源提供的节目总集数；B 站详情页下滑自动加载后续历史节目。小宇宙分享链接首屏读取公开页面，后续历史使用小宇宙账号目录分页；完整历史需要登录小宇宙账号。
- 播客、音乐、有声书三种资料库模式，主页、节目详情、搜索、收藏、下载列表。
- 本地播放列表、最近收听与收听统计；自动读取文本与章节，保留播放位置和模式。播放器已移除手动导入文本／章节、手动载入发布者文本／章节、文本来源提示及全屏切换；保留匹配逐字稿、匹配歌词和文本时间校准。
- 单集更多菜单提供详情与简介刷新；播放器及平板侧栏提供独立简介入口，保留段落、支持轻点时间戳跳转。RSS 完整摘要与 HTML 时间轴参与自动章节识别，原生章节和本地导入仍按既有优先级使用。
- 本地与迁入列表统一编辑，支持节目／书籍集合或单集成员、手动顺序、图标、封面及可见性；订阅自定义标题、简介、封面、地址与模式，刷新保留用户修改。
- 首页板块及顺序、资料库入口、订阅排序和列表／网格配置。智能列表与标签功能已移除；既有整理数据仅保留备份往返兼容，不再提供创建、编辑、筛选或快捷入口。
- 月／年／日期及全部模式统计，收听历史独立保存，删除订阅后仍保留；原始收藏、已保存、修改时间与删除记录参与备份往返。
- Android 备份导出与恢复、OPML 导出；兼容现有 iOS v1–v3，跨端导出 v3 `.feedtunebackup` 目录包或 ZIP。ZIP 迁回现有 iOS 前需解压，账号凭证不迁移。
- Apple Podcasts 分享链接转 RSS；音乐模式浏览／播放时自动匹配 QQ／网易云歌曲及歌词，回写曲名、歌手与封面，并同步播放界面和系统媒体信息；单曲更多操作可手动“匹配歌曲与歌词”，保留歌词选择及已有校准。带时间轴的歌词页可直接调整歌词延迟，每次提前／延后 100 毫秒或重置，即时生效并按歌曲与歌词来源保存。
- 有声书编辑器提供“搜刮书籍信息”，支持喜马拉雅／剧脉搜索和候选预览，回填书名、简介、封面后保存；iOS 逐字稿 JSON、说话人及按文本来源保存校准。
- 小宇宙账号逐字稿、完整节目目录、付费目录和官方收听入口；旧 RSS 可显式关联并核验平台身份。B 站原生章节、赞助片段跳过及主动重听。真实账号权限需单独验收。
- 服务持有按集／分钟睡眠定时、模式与频道倍速、人声增强及按模式高级音频设置。后台刷新约每小时由系统调度，按频道自动下载默认关闭；新增下载默认仅非计费网络，刷新后使用本地通知。
- Mini Player、完整播放器、播放队列、前后切换、跳转；底部操作栏直接显示当前倍速，右侧提供睡眠定时入口，更多菜单不再重复这两个选项。
- MediaSessionService 持有播放实例，支持后台音频、系统媒体通知及兼容的锁屏/蓝牙控制。
- Room 保存资料库、收藏和播放进度，DataStore 保存当前播放项、顺序与恢复位置；重开后等待主动播放。
- Media3 后台下载、暂停/恢复/删除。单文件 MP3/M4A/WAV 等下载完成后校验并保存独立离线文件；B 站保存稳定视频身份并在播放/下载时解析短期音频地址；HLS 支持在线播放，尚未开放流媒体下载。
- 订阅/单集身份采用 iOS 普通 RSS 的规范规则；刷新保留本地状态，相同 GUID 在不同订阅中隔离。
- 默认空资料库，没有自动添加订阅或伪造内容。
- 浅色、深色和跟随系统主题；应用与播放器独立选择，配套系统栏、原生日夜窗口及文本对比度适配。
- 设置 → 关于提供内置更新：直接检查 GitHub 公开仓库、查看说明、下载／取消及系统安装，校验大小、SHA256、包名、版本和签名。无需填写更新源，可关闭自动检查，见 [应用内更新说明](docs/APP_UPDATES.md)。
- 设置 → 账号支持 B 站扫码登录、切换和退出；登录态用于频道解析及播放／下载音源请求。设置 → 关于点击“版本”7 次可开启小宇宙隐藏账号入口，支持手机号、短信与安全验证登录，并将账号订阅中的公开节目加入播客资料库。凭证通过 Android Keystore 加密保存在本机，不进入资料库备份；两端须分别登录。说明见 [平台账号](docs/PLATFORM_ACCOUNTS.md)。

**尚未完成或验收**

第三方账号的真实登录及权限、双向备份在实际 iOS 测试资料库中的恢复、三星平板两小时锁屏与蓝牙／焦点中断、真实资料库性能和生产更新链路仍需要独立验收。公开页面转换不等于平台全功能：网易云匿名接口可能返回 -462，B 站匿名接口也可能限流；付费条目展示目录并跳转官方收听。历史高级音频失败不作为当前结论，当前固定源码的自动化结果与尚未执行的设备场景分别记录在功能对齐文档。

当前下载要求系统网络条件满足；设备厂商的后台限制、实体耳机/蓝牙、来电、长时间锁屏和耗电仍需实际设备验收。平台动态音源使用专用解析；B 站短期 CDN 地址仅在播放或下载时请求，不作为稳定资料库存储。平台接口变化仍需持续实测。

**构建**

安装 JDK 17、Android SDK Platform 37、NDK `29.0.14206865` 和 CMake `3.22.1`。在 `local.properties` 设置 `sdk.dir`，或设置 `ANDROID_HOME`。

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。正式包使用 FeedTune 的发布证书签名，安装 Debug APK 前请备份资料库。Android 要求覆盖安装使用相同证书。正式发布者可参考 [发布流程](docs/update-release.md)。

源码构建默认使用系统字体。如按小米许可从官网下载了原版 MiSans VF，可将字体文件放在 `app/src/main/res/font/misans_variable.ttf`，然后在应用外观设置中启用。 [MiSans 下载与许可](https://hyperos.mi.com/font/download)

**测试**

单元测试覆盖身份固定向量、RSS/Atom、日期和时长、XML边界、HTTP条件响应、刷新并发合并、删除级联、收藏与播放状态、下载文件有效性及队列规则。

设备流程使用测试 APK 自带的 HTTP/RSS/WAV 测试服务，运行安装后的实际界面与 MediaSession。测试内容不会加入交付 APK。设备测试分两步，用外部进程停止验证冷启动恢复；第二步依赖第一步保留的离线样例，不应把两个测试以任意顺序直接全量运行。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e class cc.feedtune.android.FirstPlaybackTest -e preserveFixture true cc.feedtune.android.test/androidx.test.runner.AndroidJUnitRunner
adb shell am force-stop cc.feedtune.android
adb shell am instrument -w -r -e class cc.feedtune.android.RestoredPlaybackTest -e restoreFixture true cc.feedtune.android.test/androidx.test.runner.AndroidJUnitRunner
```

第一步检查导入、播放、进度跳转、后台运行、Activity 重建、下载与服务器关闭后的离线播放。第二步检查冷启动恢复、离线重播及删除订阅时的队列清理。

## 许可证

FeedTune Android 自有代码采用 MIT 许可证。FeedTune 名称与启动图标为项目品牌素材，品牌使用权由权利人保留。 [MIT 许可证](LICENSE)

音乐过渡算法和部分界面实现改编自 CirrusMusic，保留原作者的版权声明和 MIT 许可。 [第三方声明](app/src/main/assets/licenses/NOTICE.txt) · [CirrusMusic 许可](app/src/main/cpp/cirrus/LICENSE)
