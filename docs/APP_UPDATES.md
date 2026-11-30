# 应用内更新

入口为“设置 → 关于 → 应用更新”。支持手动检查、每 24 小时的前台自动检查、更新说明、下载进度、取消、稍后处理，以及下载完成后的系统安装。自动检查不自动下载；关闭同一版本的提醒后不再自动弹窗，仍可在关于页查看或手动检查。关闭更新弹窗或离开设置页后，下载由应用进程继续持有；进程结束后的未完成下载下次重新开始。

新构建固定使用主仓库 [KangNa-K/FeedTune-Android](https://github.com/KangNa-K/FeedTune-Android) 的更新清单，无需手动输入地址：

`https://raw.githubusercontent.com/KangNa-K/FeedTune-Android/main/update/version.json`

2026-11-30 之前发布的安装包仍使用 `FeedTune-Android-updates` 的固定地址。旧仓库保留为兼容镜像，每小时同步主仓库清单，也可由发布者手动触发同步；安装包与后续版本统一在主仓库发布。仓库合并不会改变已发布 APK 的字节、版本号或签名，也不会修改已安装应用中的地址。详见 [仓库合并说明](REPOSITORY_MERGE.md)。

首次公开版本为 0.2.0（versionCode 2）。关于页只提供“检查更新”和“自动检查更新”，不再提供更新源编辑。旧版保存的空地址或自定义地址会自动迁移到上述公开仓库，并清除旧源对应的候选版本与检查记录；自动检查开关保留。关闭自动检查后，仍可随时手动检查。

安装包通过 GitHub Releases 分发。客户端负责检查和下载安装；发布方的签名与上传步骤见 [发布流程](update-release.md)。下方示例域名仅演示 JSON 格式，不能作为真实下载地址。

更新 JSON 格式：

```json
{
  "versionCode": 3,
  "versionName": "0.3.0",
  "apkUrl": "https://your-release-host.example/feedtune/FeedTune-0.3.0.apk",
  "sha256": "替换为安装包的64位十六进制SHA256",
  "size": 12345678,
  "minSdk": 26,
  "notes": "本次更新说明，可使用换行。"
}
```

`versionCode` 必须递增，不能用显示版本字符串排序。`versionCode`、`versionName`、`size`、`sha256` 必须与实际 APK 完全一致；`size` 为字节数，当前上限 250 MiB。`minSdk` 可省略，默认 26。界面将更新说明作为纯文本显示。

发布时先上传安装包，核对可下载性、签名及 SHA256，再更新 JSON。覆盖安装要求与已安装版本使用同一签名；debug 和 release 使用不同证书时不能互相覆盖。当前实现要求 APK 的当前签名集合一致，未实现签名密钥轮换。

客户端只接受不含用户名、密码或 fragment 的 HTTPS 地址，禁止 HTTPS 跳转到 HTTP。JSON 最大 128 KiB。下载时限制字节数、验证 SHA256，并验证 APK 的包名、版本、最低系统要求和签名；安装前再次验证。文件通过仅共享 `cache/updates/` 的 FileProvider 授权给系统安装器。Android 的“允许此来源安装应用”权限仅在用户点击安装时申请，返回后继续安装；最终安装仍由用户在系统界面确认。

已成功检查的新版信息保留在本地，下载后的文件若仍在缓存中可继续安装；缓存被系统清理或校验失败时需要重新下载。自动检查失败保持安静，并至少间隔 15 分钟重试；手动检查显示错误并允许立即重试。
