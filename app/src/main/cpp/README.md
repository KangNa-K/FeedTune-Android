# FeedTune advanced audio integration

The implementation lives in `playback/`, this C++ directory, playback JVM tests and
`AdvancedAudioTest.kt`. It keeps one Media3 MediaSessionService and one logical
`ForwardingSimpleBasePlayer`, backed by two ExoPlayer decks sharing the **same**
`app.downloads.playbackDataSourceFactory`. MediaItems (URI, cache key and request
configuration) and realized shuffle order are copied to the standby deck. A handoff
redirects the logical player to the already playing deck, then drains/releases the
old one. A native-independent equal-power crossfade remains available if loading
this library fails. Status text distinguishes actual smart mixing from that fallback.

## Toolchain and Gradle (owned by main task)

Verified with NDK **29.0.14206865**, CMake **3.22.1**, C++20, Android API 26.
The standalone native arm64 build passes with this toolchain. The shared library
sets a 16 KB maximum ELF page size; it has no Qt, FFmpeg or external native package
dependency. The Cirrus MIT license is retained in `cirrus/LICENSE`.

```kotlin
android {
    // Keep the main task's external ndkPath/cmake.dir setup.
    defaultConfig {
        externalNativeBuild {
            cmake {
                targets += "feedtune_audio"
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}
```

Keep existing Media3 **1.11.1** dependencies (`media3-exoplayer`,
`media3-exoplayer-hls`, `media3-session`, `media3-datasource-okhttp`), AndroidX
Core, DataStore and coroutines. The extractor and common artifacts containing
metadata, `ForwardingSimpleBasePlayer` and PCM processor interfaces are already
transitive; no extra Maven library is required. JUnit/Robolectric/AndroidX test
and Compose test dependencies are the project's existing dependencies.
`NativeAudio` is `@Keep`, including its JNI names.

Application integration remains `PlaybackConnection(context, repository)`.
The service directly uses `app.settings.settings: StateFlow<AppSettings>` and
`app.repository as LocalContentRepository`. Analysis requires the separate
`app.downloads.analysisDataSourceFactory` whose cache is the **streaming** LRU and
whose upstream is null. Completed downloads are analysed through episode.localPath.
No cache upstream or network address is passed to MediaExtractor/MediaCodec.

## Native behavior and Android execution

`cirrus/{analysis,rhythm,key,spectrum,automation,transition,mix}.*` are source ports
of CirrusMusic's pure automix algorithms. Qt integer aliases are replaced with
standard types. Qt logging, key display and Qt serialization are removed. BS.1770
K-weighting and gating, 10 ms silence boundaries, fade detection, spectral flux,
Ellis beat tracking, grid fitting, chroma/key confidence, harmony, vocal exclusion,
the transition planner and PCM filters/echo retain their original algorithms.
The private `analysis_codec.cpp` is a checked, versioned Android cache format.
`Analysis.samplePeak` is an added measured decoded peak, not a claimed true peak.

`androidPlan` preserves BeatMix and FilterOut. Smart mixing may be longer than
12 seconds when the reference chooses 4/8/16 bars; the fixed crossfade setting is
clamped to 1–12 seconds. Complete local analysis is required for outgoing edge
information. Cirrus's continuous-recording rule retains gapless playback.
Timed document cues (including offset) become vocal exclusion spans; unknown end
positions use the next cue, and an unbounded final cue is omitted.

The JNI plan includes **exact** time/value points for gainOut, gainIn, bassCutOut,
bassCutIn, sweepOut and echoSend plus style/reason, delays, bars and echo parameters.
It does not sample away the 60 ms bass swap or 30 ms entrance. `DeckDsp` executes
the reference Cirrus Mixer for each role. Main sends immutable commands;
NormalizationProcessor owns all DSP handles on its renderer thread. PCM position
is derived from `StreamMetadata.positionOffsetUs` and sample counts, before speed
processing. Filter state persists across blocks. Outside an overlap the original
PCM passes unchanged; the filters can warm without modifying the output.
At source EOF the outgoing processor generates the remaining echo tail (at most
4 s) and Media3 drains it before releasing the deck.

Independent AudioTracks can start at different times. The controller schedules
against the outgoing media clock, honours inDelayMs, measures the two clocks,
permits up to three incoming corrections with measured seek latency, without time
stretching, and cancels an on-beat transition if the observed deviation cannot
settle within 15 ms. A short scheduling delay advances the incoming media position
on the original plan's phase; a longer delay asks Cirrus for a future usable bar.
An on-beat logical handoff waits for measured alignment. It publishes
`beat_alignment_ms` in session extras for device acceptance (at most four updates
per second, while checking clocks ten times per second).
This is a player-clock measurement; physical output/device latency still requires
device acceptance. Do not equate host planner alignment with measured device audio.

Preparation freezes a plan by its musical inputs, durations, settings and vocal
spans. READY alone does not replan/recreate the just-prepared stream. Only after
the standby is READY may the outgoing PCM automation be armed, at least 400 ms
ahead of rendered PCM. A missing deadline retains the decoder and replans with
1.5 s preparation lead; insufficient remaining room preserves full playback.
`正在预载` and `已预载` reflect the actual decoder state. Source failures carry
their Media3 error code, distinct from timing/format/alignment fallbacks. Session
extras include `transition_detail` for clocks, rendered PCM, preparation state and
plan start; diagnostics never replace the real two-playing-deck count.

Only PlaybackFocus owns audio focus and the becoming-noisy receiver. ExoPlayer
focus/noisy handling is disabled on both decks. Transient loss cancels an overlap
and pauses the logical deck; music can duck under navigation, spoken content
pauses. Permanent loss and unplug pause without reviving an old fade. Every pause,
seek, speed change, selection, repeat/shuffle change and queue mutation invalidates
the transition generation and disposes the nonlogical deck. Source errors and
buffering during audible overlap also cancel. An incoming stream that ends early cannot leave a
stuck transition. Notification/session volume remains distinct from per-deck gain.

Normalization requires ReplayGain track gain **and** track peak, or complete local
BS.1770 measurement. Silence/invalid metadata does not activate it. Measured gain
target is -16 LUFS, gain <=4x, with -1 dBFS and 3 dB of sample-peak headroom.
Software PCM gain can actually raise quiet files; float bypass and offload are
disabled. Individual normalized samples and combined transition peaks are bounded;
filter/echo mixes reserve a shared master bound for two individually limited decks.
Without measurements `normalizationActive=false` and playback continues at unity.

Local analysis runs on one background-priority thread. Its durable identity is a
full audio content SHA-256 plus Cirrus/Android algorithm and format version. URI/
size/mtime are merely in-memory source lookup hints, never persistent cache keys.
Selection revalidates content. Caches are bounded (32 in memory, 64 durable); only
complete cached single-file sources up to 512 MB and decodes up to two hours,
mono/stereo PCM16/float at 8–192 kHz are analysed. Unsupported inputs remain
observable fallbacks. Mono analysis preserves mono energy and records the original
sample peak. WAV/raw audio bypasses MediaCodec and is fed through MediaExtractor.

The logical listening clock uses elapsedRealtime, flushes at 30 s or state/item
changes, never sums deck clocks and never uses media position deltas. Pause,
buffering and seek delays do not create listening duration. Session persistence
retains speed, shuffle and repeat; resumeOnStart defaults false. A changed default
speed applies to a new explicit selection only. Restore awaits
`SettingsRepository.awaitLoaded(): AppSettings` (the first real DataStore read),
applies that returned value and uses its resumeOnStart flag. The initial stateIn
defaults cannot decide whether to resume.

## Tests and validation

No Gradle command is run by the audio worker. Main owns integrated Android/JVM/
instrumentation runs.

Native host validation:

```sh
cmake -S app/src/main/cpp -B /tmp/feedtune-audio-host -DCMAKE_BUILD_TYPE=Release
cmake --build /tmp/feedtune-audio-host -j 4
ctest --test-dir /tmp/feedtune-audio-host --output-on-failure
```

- `cirrus_reference_tests`: 20 reference test methods/fixtures with their meaningful
  assertions retained, including LUFS at four rates, BPM/bars/keys, drift, vocals,
  natural endings and continuous recordings. Qt fuzzy float comparisons become
  numeric tolerances; no Qt dependency remains.
- `android_audio_tests`: truncation/corrupt caches, all 12 fixed fade durations,
  equal-power curves, late seek/repeat and invalid measurements.
- `audio_golden_tests`: generated measurements and tolerance assertions. Results
  in `tests/golden-measurements.csv` are observations, not bit-exact DSP requirements.
- `deck_dsp_tests`: **BeatMix retained**, bar landing <5 ms from the generated ground
  truth, exact automation serialization including bass swap, real 60 Hz attenuation
  before/after the swap, echo tails across zero-input blocks, identical whole versus
  chunked sweep output, and **FilterOut retained** at incompatible tempos. Results
  are recorded in `tests/dsp-measurements.csv`.

Playback JVM tests cover gain/peak bounds, invalid metadata, per-frame power,
software amplification, checkpoint speed/shuffle/repeat defaults and listening
chunks without overlap or pause double counting. The 19 pure policy/listening/
queue tests also pass under a direct Kotlin compiler/JUnit run outside Gradle,
including clock correction with nonzero incoming offset/delay and positive or
negative startup drift, rendered-PCM preparation lead and bounded phase catch-up.
Four NormalizationProcessor tests pass directly under Robolectric, including a
renderer reset after a new target is set. Resets release native handles while
preserving the main thread's latest immutable command/normalization target.
Kotlin playback, playback tests and instrumentation
sources compile directly against Media3 1.11.1 without invoking Gradle.

`AdvancedAudioTest` generates nonzero stereo chords/drums and real loopback RSS/WAV
sources. It covers two playing decks and one logical handoff, pause/seek/reorder/
clear, transient focus, local SMART+normalization and a longer true beat-mix fixture
with observed clock alignment. It is disjoint from FirstPlaybackTest and
RestoredPlaybackTest, which main runs unchanged. AdvancedAudioTest has been authored
but its installed-device results must be supplied by main; no device acceptance is
claimed from host tests.

The build8 installed test's four overlap timeouts were investigated on
emulator-5582. Debugger field observations showed both real decks READY,
playWhenReady=true, suppression=0 and nonzero volume; publishedDecks changed to
2, and the service session bundle contained active_audio_decks=2. The test was
blocked inside Compose runOnIdle during the overlap and only read the bundle
after the count had returned to 1. Media reads/actions now use instrumentation
runOnMainSync, without waiting for UI idle. A controller listener retains a
bounded extras history in timeout messages. PlaybackConnection also reacts to
onExtrasChanged immediately.

The next installed run (`artifacts/cirrus-advanced-audio-2.txt`) passed focus and
pause/seek/reorder/clear. The other three failures exposed genuine scheduling
issues: immediately treating BUFFERING at a deadline as permanent preload failure,
recomputing/restarting the stream on READY, and cancelling any on-beat start more
than 30 ms late under main-thread load. The preparation/phase fixes above address
these paths without changing generated music, weakening the two-deck assertion,
or replacing smart styles. A new native regression retains an 8-bar beat mix after
missing the original 16-bar start, with measured planned alignment error 0 ms.
The latest source requires another unified rebuild and fresh emulator run; the
three installed failures are not claimed as passes from host tests.
