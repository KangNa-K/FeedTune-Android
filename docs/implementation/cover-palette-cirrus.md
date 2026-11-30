# Cirrus 封面取色与 Android 复用

参考源码：`Guang233/CirrusMusic`，本次检查的提交为 `fb22d386e74a5eca2c237f1d5d000a4e1110285f`。

## 从封面到主色

[cover_palette.cpp](https://github.com/Guang233/CirrusMusic/blob/fb22d386e74a5eca2c237f1d5d000a4e1110285f/ui/theme/cover_palette.cpp) 将封面缩至最长边 128 px，用 Material Color Utilities 的 Celebi 算法量化为最多 128 种颜色，再在 HCT 空间评分。

1. 彩度低于 5 的颜色不参与色相投票。白色和灰色在 HCT 中也有数值色相；让它们投票容易将白底红字的封面误判为青色。
2. 每个候选色的占比使用其附近 30° 色相的合计占比。评分为 `邻域占比 × 100 × 0.7 + (彩度 − 48) × 权重`，彩度低于 48 时权重为 0.1，否则为 0.3。
3. 排除彩度低于 5、色相邻域占比不超过 1% 的候选。若全部被排除，则用相同评分取消过滤后重排。
4. 候选色按评分排序，色相间隔从 90° 逐渐放宽至 15°，最多保留四个强调色，第一个作为种子。
5. 单独计算“真实彩色区域”：HCT 彩度至少为 15 的像素占比不足 10% 时，判定为黑白封面，将种子改为零彩度、全图按像素数加权的平均明度。这样少量彩色角标不会让黑白封面整体偏色。

## 三处 UI 如何用色

| 界面 | Cirrus 的颜色来源 | 主要颜色角色 |
| --- | --- | --- |
| 底部 MiniPlayer | `AppShell` 的 `CoverColors`，取正在播放的封面 | 背景 `primaryContainer`，前景 `onPrimaryContainer` |
| 右侧 SidePlayer | 与 MiniPlayer 共用同一个 `CoverColors` | 同一组背景和前景，内部层级由 `PlayerTones` 派生 |
| 频道/专辑/歌单宽屏信息卡 | 独立 `CoverScheme`，取当前浏览页面的封面 | 自己的 `primaryContainer` 与 `onPrimaryContainer`；不改正在播放的取色 |

播放器配置见 [CoverColors.qml](https://github.com/Guang233/CirrusMusic/blob/fb22d386e74a5eca2c237f1d5d000a4e1110285f/ui/components/CoverColors.qml)；卡片见 [SongCollectionPage.qml](https://github.com/Guang233/CirrusMusic/blob/fb22d386e74a5eca2c237f1d5d000a4e1110285f/ui/app/SongCollectionPage.qml) 与 [cover_scheme.cpp](https://github.com/Guang233/CirrusMusic/blob/fb22d386e74a5eca2c237f1d5d000a4e1110285f/ui/theme/cover_scheme.cpp)。

[PlayerTones.qml](https://github.com/Guang233/CirrusMusic/blob/fb22d386e74a5eca2c237f1d5d000a4e1110285f/ui/components/PlayerTones.qml) 的层级公式：

| 用途 | 公式 |
| --- | --- |
| 背景 | `primaryContainer` |
| 主文字/图标 | `onPrimaryContainer` |
| 次要文字 | 前景以 72% 透明度叠在背景上 |
| 上一首/下一首等凸起控件 | 背景向前景混合 12% |
| 操作托盘 | 背景向 `surfaceContainerLowest` 混合 40% |
| 托盘内按钮 | 托盘向前景混合 8% |
| 未完成进度轨道 | 前景以 24% 透明度叠在背景上 |

这些层级用同一个色相家族形成。Cirrus 的 `Theme.mix` 按 sRGB 通道混合，Compose 的 `lerp(Color, Color)` 则在 Oklab 中混合；移植时使用显式 sRGB 混色以保留原公式的视觉关系。

## FeedTune Android 的接入

- `CoverTheme.kt`：128 px 软件位图、Celebi 量化、色相评分、黑白判定、共享 `coverPlayerColorScheme`。通过 Coil 缓存加载图片，取色放在后台 dispatcher，最近 12 个封面保留小位图和取色结果。
- `PlayerComponents.kt`：底部播放器使用封面生成的容器色与配对文字色；保留阴影，关闭会额外改变背景的 tonal elevation。
- `PlayerSide.kt`：右侧播放器使用相同配色函数，托盘和按钮由同一组角色派生。
- `FeedDetailScreen.kt`：频道卡片取当前频道封面，`publish = false`，浏览频道不会修改正在播放的全局种子。纵向卡片的小字使用共享的可读次级文字色；保留现有横向折叠表头的页面底色。

Android 复用取色算法与角色关系，保留项目现有设置：底部播放器和频道卡片跟随应用主题，右侧播放器跟随独立的播放器主题。主题模式相同且封面相同时，底部与右侧得到相同配色。

当前采用项目已有的 Tonal Spot 配色。Cirrus 还提供 Vibrant、Expressive、Fidelity 及 Material 2021/2025 规范选项；这里未增加相应设置。近灰色封面在播放器中使用 Monochrome，并保留项目的中性容器明度（浅色 91、深色 26）。因此这次迁移保证取色规则和颜色层级一致，不保证所有设置下与 Cirrus 逐像素相同。

针对 Android 的小字可读性，先按 72% 派生次级文字，再按需调整 HCT 明度，检查卡面、托盘和按钮背景上的 4.5:1 对比度。透明区域不参与量化；参与取色的半透明像素先转为不透明色，避免被量化器丢弃。

Cirrus 的 MIT 许可保存在 `app/src/main/res/raw/cirrus_notice.txt`，取色实现中也标注了来源。
