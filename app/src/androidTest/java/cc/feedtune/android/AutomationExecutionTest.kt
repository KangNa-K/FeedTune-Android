package cc.feedtune.android

import android.app.NotificationManager
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.offline.Download
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import cc.feedtune.android.automation.AutomationSettings
import cc.feedtune.android.automation.AutomationSettingsStore
import cc.feedtune.android.automation.LibraryAutomation
import cc.feedtune.android.automation.NotificationRoute
import cc.feedtune.android.core.Episode
import cc.feedtune.android.core.PlaybackMode
import cc.feedtune.android.data.FeedIdentity
import cc.feedtune.android.downloads.DownloadRecoveryWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Run serially on an isolated test install with a connected network (WorkManager's real
 * CONNECTED constraint). The notification case also needs notifications already permitted.
 * No worker test driver, direct doWork(), public RSS source, or manual audio enqueue is used.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AutomationExecutionTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application as FeedTuneApplication
    private val store get() = AutomationSettingsStore.get(app)
    private val work get() = WorkManager.getInstance(app)
    private val notices get() = app.getSystemService(NotificationManager::class.java)
    private lateinit var originalSettings: AutomationSettings
    private var fixture: AutomationHttpFixture? = null
    private var ownedFeedId: String? = null
    private var originalNotificationOp: String? = null

    @Before fun prepare() = runBlocking<Unit> {
        // Refuse to refresh somebody else's live subscriptions or consume their pending outbox.
        val existing = app.repository.committedLibrary()
        assumeTrue("Use an isolated test install without live subscriptions",
            existing.feeds.all { it.sourceUrl.startsWith("feedtune-backup:") })
        assumeTrue("An existing download/notice outbox must be drained before this test",
            store.checkpoints().values.all { it.downloadIds.isEmpty() && it.notificationIds.isEmpty() })
        assumeTrue("Real WorkManager CONNECTED requires an active device network",
            app.getSystemService(ConnectivityManager::class.java).activeNetwork != null)
        for (name in listOf(MANUAL, RECOVERY, PERIODIC)) {
            assumeTrue("Run serially, without another automation worker ($name)",
                infos(name).none { it.state == WorkInfo.State.RUNNING })
        }
        withContext(Dispatchers.Main) { app.downloads }.awaitInitialized()
        assumeTrue("Do not interrupt an existing transfer", withContext(Dispatchers.Main) {
            app.downloads.manager.currentDownloads.none {
                it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_QUEUED
            }
        })
        originalSettings = store.loaded()
        store.update { it.copy(refreshEnabled = false, notificationsEnabled = false,
            autoDownloadFeedIds = emptySet(), downloadsUnmeteredOnly = false, downloadsPaused = true) }
        cancelWork(PERIODIC)
        cancelWork(MANUAL)
        cancelWork(RECOVERY)
        fixture = AutomationHttpFixture()
    }

    @After fun restore() = runBlocking<Unit> {
        // If a precondition skipped the test, no app settings or work have been changed.
        if (!::originalSettings.isInitialized) return@runBlocking
        try {
            cancelWork(MANUAL)
            cancelWork(RECOVERY)
            ownedFeedId?.let { id ->
                val ids = app.repository.committedLibrary(id).episodes.map { it.id }
                withContext(Dispatchers.Main) { ids.forEach(app.downloads::remove) }
                await("Remove only this fixture's Media3 requests") {
                    ids.all { indexed(it) == null }
                }
                app.repository.deleteFeed(id)
                notices.cancel("refresh:$id", 0)
                store.pruneFeeds(app.repository.committedLibrary().feeds.map { it.id }.toSet())
            }
        } finally {
            try {
                originalNotificationOp?.let { setNotificationOp(it) }
            } finally {
                try {
                    store.update { originalSettings }
                    if (originalSettings.refreshEnabled) LibraryAutomation.schedule(app)
                    else cancelWork(PERIODIC)
                } finally {
                    fixture?.close()
                }
            }
        }
    }

    @Test fun actualRefreshCommitsRoomPostsDeepLinkAndDeduplicatesWithNotificationsBlocked() = runBlocking<Unit> {
        assumeTrue("Pre-grant POST_NOTIFICATIONS on this test install",
            Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(app,
                android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        assumeTrue("Enable test-app notifications before the positive notification case",
            NotificationManagerCompat.from(app).areNotificationsEnabled())
        assumeTrue("Enable the subscription update channel before this test",
            notices.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)
        val server = fixture!!
        val feedId = seed(1)
        store.update { it.copy(notificationsEnabled = true) }
        refresh()
        assertEquals(1, episodes(feedId).size)
        assertTrue(notifications(feedId).isEmpty()) // importing existing inventory is not new content

        server.publish(1, 2)
        refresh()
        val added = episodes(feedId).single { it.guid == server.guid(2) }
        assertEquals(2, episodes(feedId).size) // committedLibrary reads the owning Room transaction
        await("Worker must post the newly committed episode") { notifications(feedId).size == 1 }
        val first = notifications(feedId).single()
        assertEquals(server.title, first.notification.extras.getCharSequence("android.title").toString())
        assertEquals(added.title, first.notification.extras.getCharSequence("android.text").toString())
        val contentIntent = requireNotNull(first.notification.contentIntent)
        // Send the actual posted PendingIntent; MainActivity must receive the stable item identity.
        contentIntent.send()
        await("Posted notification must deliver its actual feed/episode deep link") {
            withContext(Dispatchers.Main) {
                val intent = compose.activity.intent
                NotificationRoute.read(intent) == NotificationRoute.Target(feedId, added.id) &&
                    intent.data?.scheme == "feedtune" && intent.data?.authority == "library" &&
                    intent.data?.pathSegments == listOf(feedId, added.id)
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("feed_detail_list").assertIsDisplayed()

        refresh()
        assertEquals(2, episodes(feedId).size)
        assertEquals("Repeat refresh must not repost/replace the notice", first.postTime,
            notifications(feedId).single().postTime)
        notices.cancel("refresh:$feedId", 0)
        await("Dismiss the fixture notice") { notifications(feedId).isEmpty() }
        refresh()
        assertTrue("Dismissed updates must not be posted again", notifications(feedId).isEmpty())

        store.update { it.copy(notificationsEnabled = false) }
        server.publish(1, 2, 3)
        refresh()
        assertEquals(3, episodes(feedId).size)
        assertTrue("In-app notification switch must not block Room refresh", notifications(feedId).isEmpty())

        // Deny only this app's notification AppOp, without revoking a permission (which kills
        // instrumentation). Restore its original mode even if an assertion or worker fails.
        originalNotificationOp = notificationOp()
        setNotificationOp("ignore")
        store.update { it.copy(notificationsEnabled = true) }
        assertFalse(NotificationManagerCompat.from(app).areNotificationsEnabled())
        server.publish(1, 2, 3, 4)
        refresh()
        assertEquals(4, episodes(feedId).size)
        assertTrue("OS notification denial must not prevent refresh", notifications(feedId).isEmpty())
        setNotificationOp(originalNotificationOp!!)
        refresh()
        assertTrue("Denied/disabled updates must not reappear on repeat refresh", notifications(feedId).isEmpty())
        assertTrue(store.checkpoints().getValue(feedId).notificationIds.isEmpty())
    }

    @Test fun actualRefreshDownloadsOnlyNewEpisodesAndDoesNotDuplicateOutboxOrMedia3Requests() = runBlocking<Unit> {
        val server = fixture!!
        val feedId = seed(1, 2)
        val history = episodes(feedId)
        store.setAutoDownload(feedId, true, history.map { it.id }.toSet())
        refresh()
        assertTrue(store.checkpoints().getValue(feedId).downloadIds.isEmpty())
        assertTrue("Enabling a channel must not download the back catalog", history.all { indexed(it.id) == null })

        server.publish(1, 2, 3)
        refresh()
        val added = episodes(feedId).single { it.guid == server.guid(3) }
        assertEquals(3, episodes(feedId).size)
        // Paused real recovery leaves a durable outbox so its identity can be checked before ack.
        assertEquals(setOf(added.id), store.checkpoints().getValue(feedId).downloadIds)
        refresh()
        assertEquals(setOf(added.id), store.checkpoints().getValue(feedId).downloadIds)
        assertEquals(3, episodes(feedId).size)
        assertTrue(history.all { indexed(it.id) == null })
        assertEquals(0, server.audioRequests(1) + server.audioRequests(2))

        await("Paused recovery must settle before enabling transfers") {
            infos(RECOVERY).let { states -> states.isNotEmpty() && states.all { it.state.isFinished } }
        }
        store.update { it.copy(downloadsPaused = false) }
        DownloadRecoveryWorker.schedule(app, replaceConstraints = true)
        await("Real recovery must persist and complete the new Media3 request", 90_000) {
            indexed(added.id)?.state == Download.STATE_COMPLETED &&
                episodes(feedId).single { it.id == added.id }.localPath?.let {
                    File(it).isFile && File(it).length() == server.audioSize.toLong()
                } == true && store.checkpoints().getValue(feedId).downloadIds.isEmpty()
        }
        val completed = indexed(added.id)!!
        assertEquals(added.audioUrl, completed.request.uri.toString())
        assertTrue(server.audioRequests(3) > 0)
        val requestCount = server.audioRequests(3)
        val downloadStarted = completed.startTimeMs
        await("Initial recovery must complete before checking the next scan") {
            infos(RECOVERY).all { it.state.isFinished }
        }
        val previousRecovery = infos(RECOVERY).map { it.id }.toSet()
        refresh()
        await("Recovery must finish the repeat refresh without recreating the request") {
            val states = infos(RECOVERY).filter { it.id !in previousRecovery }
            states.isNotEmpty() && states.all { it.state.isFinished }
        }
        assertTrue(store.checkpoints().getValue(feedId).downloadIds.isEmpty())
        assertEquals(3, episodes(feedId).size)
        assertEquals(downloadStarted, indexed(added.id)!!.startTimeMs)
        assertEquals(Download.STATE_COMPLETED, indexed(added.id)!!.state)
        assertEquals("No second audio transfer on repeat refresh", requestCount, server.audioRequests(3))
        assertTrue(history.all { indexed(it.id) == null })
        assertEquals(0, server.audioRequests(1) + server.audioRequests(2))
    }

    private suspend fun seed(vararg numbers: Int): String {
        val server = fixture!!
        server.publish(*numbers)
        val id = FeedIdentity.feedId(server.feedUrl)
        ownedFeedId = id
        app.repository.importFeed(server.feedUrl, PlaybackMode.PODCAST)
        assertEquals(numbers.size, episodes(id).size)
        return id
    }

    private suspend fun episodes(feedId: String): List<Episode> = app.repository.committedLibrary(feedId).episodes
    private fun notifications(feedId: String): List<StatusBarNotification> =
        notices.activeNotifications.filter { it.tag == "refresh:$feedId" }

    private suspend fun indexed(id: String): Download? = withContext(Dispatchers.IO) {
        app.downloads.manager.downloadIndex.getDownload(id)
    }

    /** Observe a newly enqueued unique request, not an old successful WorkInfo or lastRefreshAt. */
    private suspend fun refresh() {
        val previous = infos(MANUAL).map { it.id }.toSet()
        val previousRequests = fixture!!.feedRequests.get()
        LibraryAutomation.refreshNow(app)
        var observed: WorkInfo? = null
        await("LibraryAutomation.refreshNow must execute a new actual WorkManager request", 120_000) {
            observed = infos(MANUAL).firstOrNull { it.id !in previous }
            observed?.state?.isFinished == true
        }
        assertEquals("Actual LibraryRefreshWorker must succeed: $observed", WorkInfo.State.SUCCEEDED, observed!!.state)
        assertTrue("The local RSS server must receive this real worker request",
            fixture!!.feedRequests.get() > previousRequests)
    }

    private suspend fun infos(name: String): List<WorkInfo> = withContext(Dispatchers.IO) {
        work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
    }

    private suspend fun cancelWork(name: String) {
        withContext(Dispatchers.IO) { work.cancelUniqueWork(name).result.get(10, TimeUnit.SECONDS) }
        await("Cancel test automation $name") { infos(name).all { it.state.isFinished } }
    }

    private suspend fun await(message: String, timeoutMs: Long = 15_000, condition: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!condition()) delay(100) }
        } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(message, failure)
        }
    }

    private fun notificationOp(): String {
        val output = shell("cmd appops get ${app.packageName} POST_NOTIFICATION")
        return Regex("POST_NOTIFICATION:\\s*(allow|ignore|deny|default|foreground)")
            .find(output)?.groupValues?.get(1) ?: "default"
    }

    private fun setNotificationOp(mode: String) {
        require(mode in setOf("allow", "ignore", "deny", "default", "foreground"))
        val output = shell("cmd appops set ${app.packageName} POST_NOTIFICATION $mode")
        check(!output.contains("Error", ignoreCase = true)) { "Cannot set test-app notification mode: $output" }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    companion object {
        private const val MANUAL = "feedtune.library.refresh.manual.v1"
        private const val PERIODIC = "feedtune.library.refresh.periodic.v1"
        private const val RECOVERY = "feedtune.download.recovery.v1"
        private const val CHANNEL = "feedtune_subscription_updates"
    }
}

/** Mutable loopback-only RSS/audio fixture; validators are intentionally omitted so each worker
 * performs a real request. Request counters make an accidental historical/duplicate download visible.
 */
private class AutomationHttpFixture : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool()
    private val token = UUID.randomUUID().toString()
    val title = "Automation-$token"
    private val baseUrl = "http://127.0.0.1:${server.localPort}"
    val feedUrl = "$baseUrl/feed.xml"
    private val audio = ByteBuffer.allocate(32_044).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(32_036).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        put("data".toByteArray()).putInt(32_000)
        repeat(16_000) { putShort(0) }
    }.array()
    val audioSize get() = audio.size
    val feedRequests = AtomicInteger()
    private val requests = ConcurrentHashMap<Int, AtomicInteger>()
    @Volatile private var numbers = listOf<Int>()

    init {
        executor.execute {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                executor.execute { socket.use { runCatching { serve(it) } } }
            }
        }
    }

    fun publish(vararg values: Int) { numbers = values.toList() }
    fun guid(number: Int) = "$token-$number"
    fun audioRequests(number: Int): Int = requests[number]?.get() ?: 0

    private fun serve(socket: Socket) {
        socket.soTimeout = 5_000
        val input = socket.getInputStream().bufferedReader()
        val request = input.readLine() ?: return
        val path = request.split(' ').getOrNull(1).orEmpty().substringBefore('?')
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine() ?: break
            if (line.isBlank()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val isFeed = path == "/feed.xml"
        val number = path.removePrefix("/audio-").removeSuffix(".wav").toIntOrNull()
        val body = when {
            isFeed -> {
                feedRequests.incrementAndGet()
                ("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel>
                    <title>$title</title><description>Local automation execution fixture</description>
                    <link>$baseUrl/</link>""" + numbers.reversed().joinToString("") { n ->
                    """<item><guid isPermaLink="false">${guid(n)}</guid><title>$title episode $n</title>
                        <pubDate>Fri, 27 Nov 2026 10:00:00 GMT</pubDate>
                        <enclosure url="$baseUrl/audio-$n.wav" type="audio/wav" length="${audio.size}"/></item>"""
                } + "</channel></rss>").toByteArray()
            }
            number != null -> {
                requests.computeIfAbsent(number) { AtomicInteger() }.incrementAndGet()
                audio
            }
            else -> ByteArray(0)
        }
        val range = !isFeed && headers.containsKey("range") && body.isNotEmpty()
        val start = if (range) headers["range"]?.substringAfter("bytes=")?.substringBefore('-')
            ?.toIntOrNull()?.coerceIn(0, body.lastIndex) ?: 0 else 0
        val header = buildString {
            append(if (body.isEmpty()) "HTTP/1.1 404 Not Found\r\n" else if (range)
                "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${if (isFeed) "application/rss+xml; charset=utf-8" else "audio/wav"}\r\n")
            append("Content-Length: ${body.size - start}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (range) append("Content-Range: bytes $start-${body.lastIndex}/${body.size}\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(header.toByteArray()); write(body, start, body.size - start); flush()
        }
    }

    override fun close() { server.close(); executor.shutdownNow() }
}
