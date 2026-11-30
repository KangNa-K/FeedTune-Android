package cc.feedtune.android.playback

import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk=[35],application=android.app.Application::class)
class ReplayGainMetadataTest {
    @Test fun requiresTrackPeakAndTrackGainTogether() {
        val metadata=ReplayGainMetadata()
        metadata.add(Metadata(VorbisComment("replaygain_track_gain","+3.0 dB")))
        assertNull(metadata.gain)
        metadata.add(Metadata(VorbisComment("REPLAYGAIN_TRACK_PEAK","0.2")))
        assertTrue(metadata.gain!!>1f)
        metadata.clear();assertNull(metadata.gain)
    }
    @Test fun albumTagsOrInvalidPeakDoNotPretendToBeTrackMeasurements() {
        val metadata=ReplayGainMetadata()
        metadata.add(Metadata(VorbisComment("REPLAYGAIN_ALBUM_GAIN","3 dB"),VorbisComment("REPLAYGAIN_ALBUM_PEAK",".4")))
        assertNull(metadata.gain)
        metadata.add(Metadata(VorbisComment("REPLAYGAIN_TRACK_GAIN","3 dB"),VorbisComment("REPLAYGAIN_TRACK_PEAK","NaN")))
        assertNull(metadata.gain)
    }
}
