# 仓库合并说明

2026-11-30，`FeedTune-Android-updates` 的发布历史合入 `FeedTune-Android`。源码、正式安装包、发布说明及更新清单统一由本仓库维护。

## 保留的数据

- 保留主仓库原有 Git 历史、Star 和许可证。
- 迁入更新仓库的全部 15 个提交及 13 个发布标签，提交与标签的 SHA 保持一致，包括初始提交的签名；通过双亲合并提交连接两段历史。
- 迁入 13 个历史 Release 的原有标题、说明和 APK；逐个核对 APK 大小、SHA256 及签名证书。GitHub 为迁入的 Release 和资产分配新 ID，发布时间为迁入时间；原始公开时间记录在下表。
- 最新正式版本仍为 0.3.14（versionCode 20），未重建或重新签名安装包。

## 历史标签与源码边界

迁入的 `release-0.2.0` 至 `release-0.3.14` 标签原本来自只存放更新文件的仓库，指向当时的 README／更新清单提交，不代表对应 APK 的完整构建源码。迁移保留其原始指向，避免把当前源码错误标记成历史版本源码。未来新版本的标签应指向实际构建所用的源码提交。

| 原发布标签 | 原公开时间（UTC） | 原标签提交 |
| --- | --- | --- |
| `release-0.2.0` | 2026-11-27T03:45:26Z | `7d3d87624dd64e5a38a22616c92a0e668f2a3daf` |
| `release-0.2.1` | 2026-11-27T07:51:34Z | `44d085fa5fc52e3a971b08e4022638ffd7b3e841` |
| `release-0.2.2` | 2026-11-27T08:58:52Z | `66dad2b8c8d88b784e294ccc95ee716669d2a846` |
| `release-0.2.3` | 2026-11-27T09:52:36Z | `80bfe090f063b41ec57b80da94e3a098b9b724cf` |
| `release-0.3.0` | 2026-11-28T11:15:30Z | `caeb4bf66054d07513a68309edda15e468eb146f` |
| `release-0.3.1` | 2026-11-28T23:10:11Z | `b42da2e839a32b0bc95a57ba8cc73cde543538fb` |
| `release-0.3.2` | 2026-11-29T00:38:07Z | `3703bbad60d0d8c1ef893a47a24157ca3bb03e2b` |
| `release-0.3.8` | 2026-11-29T06:02:14Z | `79d8d7a910b291488a73bba7e2fbce8dbe0cfb27` |
| `release-0.3.9` | 2026-11-29T06:33:11Z | `ab10b2fb51cdc4a6fb7a96109e57d417c76a53c2` |
| `release-0.3.11` | 2026-11-29T07:35:31Z | `760b519e3352afe66dfe3b19052a59e7ca009ad8` |
| `release-0.3.12` | 2026-11-29T09:10:59Z | `3c428a6fcec9a613c90e21b1f6f9d4d21b35f0e5` |
| `release-0.3.13` | 2026-11-29T10:57:43Z | `da3dba91ad962f38b16912cdf4e45ff3dd6b60d9` |
| `release-0.3.14` | 2026-11-29T12:18:18Z | `f3e0ebc7b3908aec7a0da2a7289a9315f4bf7abe` |

## 旧版自动更新兼容

新构建使用 `https://raw.githubusercontent.com/KangNa-K/FeedTune-Android/main/update/version.json`。已发布 APK 的固定地址仍指向旧仓库，因此 `FeedTune-Android-updates` 保持为兼容镜像，不再单独发布新版本。旧仓库的定时工作流每小时核对主仓库清单，验证资产 SHA256、大小与版本后同步，也可在发布时手动触发。

兼容入口必须保持可访问并可同步；不能删除、改名或归档。旧 Release 和原下载地址继续保留。后续发布只在主仓库上传 APK、更新主清单，并按 [发布流程](update-release.md) 触发和核验兼容同步。
