package cc.feedtune.android.playback

import android.app.Application
import cc.feedtune.android.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaybackPreferenceStoreTest {
    @Test fun channelWinsOverModeAndModesStayIndependent() {
        val p = PlaybackPreferences()
            .withSpeed(PlaybackMode.PODCAST, "a", 1.25f, false)
            .withSpeed(PlaybackMode.PODCAST, "a", 1.75f, true)
            .withDialogue(PlaybackMode.PODCAST, "a", true, false)
            .withDialogue(PlaybackMode.PODCAST, "b", false, true)
        assertEquals(1.75f, p.speed(PlaybackMode.PODCAST, "a", 1f), 0f)
        assertEquals(1.25f, p.speed(PlaybackMode.PODCAST, "b", 1f), 0f)
        assertEquals(1f, p.speed(PlaybackMode.MUSIC, "a", 1f), 0f)
        assertTrue(p.dialogue(PlaybackMode.PODCAST, "a"))
        assertFalse(p.dialogue(PlaybackMode.PODCAST, "b"))
        assertFalse(p.dialogue(PlaybackMode.MUSIC, "a"))
    }
    @Test fun changingModeDefaultClearsOnlyCurrentChannelOverride() {
        val p = PlaybackPreferences().withSpeed(PlaybackMode.PODCAST, "a", 2f, true)
            .withSpeed(PlaybackMode.PODCAST, "b", 1.75f, true)
            .withSpeed(PlaybackMode.PODCAST, "a", 1.5f, false)
        assertFalse(p.hasChannelSpeed(PlaybackMode.PODCAST, "a"))
        assertEquals(1.5f, p.speed(PlaybackMode.PODCAST, "a", 1f), 0f)
        assertEquals(1.75f, p.speed(PlaybackMode.PODCAST, "b", 1f), 0f)
        assertEquals(p, p.withSpeed(PlaybackMode.PODCAST, "a", Float.NaN, true))
    }
    @Test fun storeRestoresSettingsAndRemainingTimersAcrossInstances(): Unit = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val expected = PlaybackPreferences().withSpeed(PlaybackMode.AUDIOBOOK, "book", 1.75f, true)
            .withDialogue(PlaybackMode.AUDIOBOOK, "book", true, true)
            .copy(timers = mapOf(PlaybackMode.AUDIOBOOK to SleepTimerState(SleepTimerKind.AFTER_EPISODES, remainingEpisodes = 3)))
        PlaybackPreferenceStore(context).write(expected)
        assertEquals(expected, PlaybackPreferenceStore(context).read())
        PlaybackPreferenceStore(context).write(PlaybackPreferences())
    }
    @Test fun malformedOrFutureFieldsDoNotInjectUnsafeSpeeds() {
        val p = PlaybackPreferenceStore.decode("""{"modeSpeeds":{"PODCAST":100,"MUSIC":1.5,"FUTURE":2},"channelDialogue":{"a":"true"},"extra":3}""")
        assertEquals(1f, p.speed(PlaybackMode.PODCAST, null, 1f), 0f)
        assertEquals(1.5f, p.speed(PlaybackMode.MUSIC, null, 1f), 0f)
        assertTrue(p.channelDialogue.isEmpty())
        assertEquals(PlaybackPreferences(), PlaybackPreferenceStore.decode("broken"))
    }
}
