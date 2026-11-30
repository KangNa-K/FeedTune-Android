package cc.feedtune.android.playback

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import cc.feedtune.android.accounts.AccountContentOutcome
import cc.feedtune.android.accounts.XiaoyuzhouAudioException
import cc.feedtune.android.accounts.requireXiaoyuzhouAudioUrl
import cc.feedtune.android.core.XiaoyuzhouPaidAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Resolve at media open, so restored queues and automatic continuation use the current account. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class XiaoyuzhouAudioResolver(
    private val resolve: suspend (String) -> AccountContentOutcome<String>,
) : ResolvingDataSource.Resolver {
    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val id = XiaoyuzhouPaidAudio.episodeId(dataSpec.uri.toString()) ?: return dataSpec
        val url = runBlocking(Dispatchers.IO) { resolve(id) }.requireXiaoyuzhouAudioUrl()
        return dataSpec.buildUpon().setUri(url).build()
    }
}

internal fun Throwable.xiaoyuzhouPlaybackMessage(): String? =
    generateSequence(this) { it.cause }.take(12).filterIsInstance<XiaoyuzhouAudioException>()
        .firstOrNull()?.message
