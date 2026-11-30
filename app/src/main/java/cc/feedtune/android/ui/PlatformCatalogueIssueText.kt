package cc.feedtune.android.ui

import cc.feedtune.android.data.PlatformCatalogueIssue
import cc.feedtune.android.data.PlatformCatalogueProblem

internal fun catalogueIssueText(issue: PlatformCatalogueIssue): String = when (issue.problem) {
    PlatformCatalogueProblem.LOGIN_REQUIRED -> "请登录小宇宙账号；已有缓存仍可查看。登录失效时请重新登录。"
    PlatformCatalogueProblem.FORBIDDEN -> "小宇宙拒绝了本次请求，请在官方应用中核实账号权限后重试。"
    PlatformCatalogueProblem.RATE_LIMITED -> issue.retryAfterSeconds?.let { "请求过于频繁，请至少等待 $it 秒后重试。" }
        ?: "请求过于频繁，请稍后重试。"
    PlatformCatalogueProblem.NETWORK -> "目录更新失败，请检查网络后重试。已有缓存已保留。"
    PlatformCatalogueProblem.INVALID_RESPONSE -> "目录数据未能完整读取，请稍后重试。已有缓存已保留。"
    PlatformCatalogueProblem.UNSUPPORTED_SOURCE -> "此订阅没有有效的小宇宙关联，请先关联官方节目，再刷新目录。"
    PlatformCatalogueProblem.CACHE_READ -> "本机目录缓存未能读取，请刷新目录重试。"
    PlatformCatalogueProblem.CACHE_WRITE -> "目录未能保存到本机，请检查剩余空间后重试。"
    PlatformCatalogueProblem.FEED_CHANGED -> "订阅已删除或地址已变更，请关闭后重新打开目录。"
}

