package cc.feedtune.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** Shared by the app bar and page so resizing never changes the current route. */
@Stable
internal class LibraryNavigation(collection: String? = null) {
    var collection by mutableStateOf(collection)

    companion object {
        val Saver = listSaver<LibraryNavigation, String>(
            save = { listOf(it.collection.orEmpty()) },
            restore = { LibraryNavigation(it[0].ifEmpty { null }) },
        )
    }
}

@Stable
internal class SettingsNavigation(category: String? = null, account: String? = null) {
    var category by mutableStateOf(category)
    var account by mutableStateOf(account)
    val title: String get() = account ?: category ?: "设置"
    val backDescription: String get() = if (account != null) "返回账号" else "返回设置分类"

    fun back() {
        if (account != null) account = null else category = null
    }

    companion object {
        val Saver = listSaver<SettingsNavigation, String>(
            save = { listOf(it.category.orEmpty(), it.account.orEmpty()) },
            restore = { SettingsNavigation(it[0].ifEmpty { null }, it[1].ifEmpty { null }) },
        )
    }
}

/** Non-null when the compact shell already renders this page's title and back button. */
internal val LocalCompactPageTitle = staticCompositionLocalOf<String?> { null }
