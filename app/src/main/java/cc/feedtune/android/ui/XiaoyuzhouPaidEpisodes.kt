package cc.feedtune.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.Feed

/** The account catalogue augments the same episode list, including purchased-only shows. */
@Composable
internal fun RefreshXiaoyuzhouAccountCatalogue(feed: Feed) {
    val app = LocalContext.current.applicationContext as FeedTuneApplication
    val accounts by app.accounts.state.collectAsStateWithLifecycle()
    val podcastId by remember(feed.id, feed.sourceUrl) { app.repository.catalogue.observePodcastId(feed) }
        .collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(feed.id, feed.sourceUrl, feed.refreshedAt, podcastId, accounts.xiaoyuzhou) {
        if (accounts.xiaoyuzhou != null && podcastId != null) {
            app.repository.catalogue.load(feed, podcastId, app.accounts::catalogue)
        }
    }
}
