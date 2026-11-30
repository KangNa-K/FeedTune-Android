package cc.feedtune.android.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val Context.playbackStore by preferencesDataStore("playback_session")

internal data class StoredSession(val items: List<MediaItem>, val index: Int, val position: Long, val speed: Float,
    val shuffle: Boolean = false, val repeatMode: Int = 0, val wasPlaying: Boolean = false)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackSessionStore(context: Context) {
    private val dataStore = context.applicationContext.playbackStore
    private val key = stringPreferencesKey("session_v1")
    private val writes = Mutex()

    suspend fun read(): StoredSession? = withContext(Dispatchers.IO) { runCatching {
        val raw = dataStore.data.first()[key] ?: return@runCatching null
        val value = JSONObject(raw)
        val array = value.getJSONArray("items")
        val items = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            MediaItem.Builder().setMediaId(item.getString("id"))
                .setUri(item.getString("uri"))
                .setCustomCacheKey(item.getString("id"))
                .setMediaMetadata(MediaMetadata.Builder()
                    .setTitle(item.optString("title"))
                    .setArtist(item.optString("author"))
                    .setArtworkUri(item.optString("artwork").takeIf(String::isNotBlank)?.let(Uri::parse))
                    .setIsPlayable(true).setIsBrowsable(false)
                    .setMediaType(item.optInt("mediaType",MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE))
                    .setExtras(Bundle().apply {
                        putBoolean(MANUAL, item.optBoolean(MANUAL))
                        putString(REMOTE_URL, item.optString(REMOTE_URL))
                        putLong(DURATION, item.optLong(DURATION))
                        putString(FEED_ID, item.optString(FEED_ID))
                        putString(PLAYBACK_MODE, item.optString(PLAYBACK_MODE))
                    }).build()).build()
        }
        if (items.isEmpty()) null else StoredSession(
            items, value.optInt("index").coerceIn(items.indices),
            value.optLong("position").coerceAtLeast(0),
            value.optDouble("speed", 1.0).toFloat().takeIf { it.isFinite() }?.coerceIn(.5f, 3f) ?: 1f,
            value.optBoolean("shuffle", false), value.optInt("repeat", 0).coerceIn(0,2),
            value.optBoolean("wasPlaying", false),
        )
    }.getOrNull() }

    suspend fun write(items: List<MediaItem>, index: Int, position: Long, speed: Float,
        shuffle: Boolean = false, repeatMode: Int = 0, wasPlaying: Boolean = false) = writes.withLock {
        withContext(Dispatchers.IO) {
        val array = JSONArray()
        items.forEach { item ->
            val metadata = item.mediaMetadata
            array.put(JSONObject().apply {
                put("id", item.mediaId)
                put("uri", item.localConfiguration?.uri.toString())
                put("title", metadata.title?.toString().orEmpty())
                put("author", metadata.artist?.toString().orEmpty())
                put("mediaType",metadata.mediaType ?: MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                put("artwork", metadata.artworkUri?.toString().orEmpty())
                put(MANUAL, metadata.extras?.getBoolean(MANUAL) == true)
                put(REMOTE_URL, metadata.extras?.getString(REMOTE_URL).orEmpty())
                put(DURATION, metadata.extras?.getLong(DURATION) ?: 0)
                put(FEED_ID, metadata.extras?.getString(FEED_ID).orEmpty())
                put(PLAYBACK_MODE, metadata.extras?.getString(PLAYBACK_MODE).orEmpty())
            })
        }
        val encoded = JSONObject().put("items", array).put("index", index)
            .put("position", position).put("speed", speed.toDouble())
            .put("shuffle", shuffle).put("repeat", repeatMode.coerceIn(0,2)).put("wasPlaying",wasPlaying).toString()
        dataStore.edit { it[key] = encoded }
        }
    }
}
