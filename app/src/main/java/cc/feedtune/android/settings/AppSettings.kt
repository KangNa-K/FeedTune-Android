package cc.feedtune.android.settings

import cc.feedtune.android.core.PlaybackMode

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class SeedSource { SYSTEM, COVER, FIXED }
enum class TrackTransition { GAPLESS, CROSSFADE, SMART }

/** Only these advanced controls are mode scoped. Speed/dialogue retain their
 * existing preference store and channel override behavior.
 */
data class AdvancedPlaybackSettings(
    val transition: TrackTransition = TrackTransition.GAPLESS,
    val crossfadeSeconds: Int = 6,
    val normalizeVolume: Boolean = false,
    val skipSilence: Boolean = false,
)

data class AppSettings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val seedSource: SeedSource = SeedSource.SYSTEM,
    val seedColor: Long = 0xFFB94235,
    val useMiSans: Boolean = true,
    val reducedMotion: Boolean = false,
    val playerLyricsShown: Boolean? = null,
    val playerTheme: ThemeMode = ThemeMode.SYSTEM,
    val remainingTime: Boolean = false,
    val miniFavorite: Boolean = true,
    val miniQueue: Boolean = true,
    val miniWave: Boolean = true,
    val dockPlayer: Boolean = true,
    val sidebarExpanded: Boolean = true,
    val xiaoyuzhouLoginEnabled: Boolean = false,
    val defaultSpeed: Float = 1f,
    val rewindSeconds: Int = 10,
    val forwardSeconds: Int = 30,
    val resumeOnStart: Boolean = false,
    val transition: TrackTransition = TrackTransition.GAPLESS,
    val crossfadeSeconds: Int = 6,
    val normalizeVolume: Boolean = false,
    val textSize: Float = 24f,
    val textLineHeight: Float = 1.5f,
    val textBold: Boolean = false,
    val textCentered: Boolean = false,
    val showTranslation: Boolean = true,
    val showRomanization: Boolean = true,
    val wordHighlight: Boolean = true,
    val cacheLimitMb: Int = 1024,
    val shareTemplate: String = "{title} — {author}\n{link}",
    val diagnosticsUntil: Long = 0,
    val lastProblemAt: Long = 0,
    // Retain the legacy global fields above as defaults for unconfigured modes.
    val skipSilence: Boolean = false,
    val modePlaybackSettings: Map<PlaybackMode, AdvancedPlaybackSettings> = emptyMap(),
    val playerLyricSize: Float = 40f,
    val playerLyricSpacing: Float = 9f,
    val playerLyricWeight: Int = 700,
    val playerLyricAlign: Int = 0,
    val playerLyricBlur: Boolean = true,
) {
    fun advancedPlayback(mode: PlaybackMode): AdvancedPlaybackSettings = (modePlaybackSettings[mode]
        ?: AdvancedPlaybackSettings(transition, crossfadeSeconds, normalizeVolume, skipSilence))
        .let { it.copy(crossfadeSeconds = it.crossfadeSeconds.coerceIn(1, 12)) }

    fun withAdvancedPlayback(mode: PlaybackMode, change: (AdvancedPlaybackSettings) -> AdvancedPlaybackSettings): AppSettings {
        val updated = change(advancedPlayback(mode))
        return copy(modePlaybackSettings = modePlaybackSettings +
            (mode to updated.copy(crossfadeSeconds = updated.crossfadeSeconds.coerceIn(1, 12))))
    }

    /** Resolve from original settings each time; never chain an already resolved
     * value across mode changes, which would leak one mode's values into another.
     */
    fun forPlaybackMode(mode: PlaybackMode): AppSettings {
        val value = advancedPlayback(mode)
        return copy(transition = value.transition, crossfadeSeconds = value.crossfadeSeconds,
            normalizeVolume = value.normalizeVolume, skipSilence = value.skipSilence, modePlaybackSettings = emptyMap())
    }
}
