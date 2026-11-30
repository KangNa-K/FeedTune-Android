package cc.feedtune.android.automation

import android.content.Context
import cc.feedtune.android.FeedTuneApplication
import cc.feedtune.android.core.LibrarySnapshot

/** Workers share the owning Room transaction, including startup migration and user metadata. */
internal class CommittedLibraryReader(context: Context) {
    private val app = context.applicationContext as FeedTuneApplication
    suspend fun snapshot(feedId: String? = null): LibrarySnapshot = app.repository.committedLibrary(feedId)
}
