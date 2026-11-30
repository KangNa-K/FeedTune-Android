package cc.feedtune.android.ui

import android.app.Application
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import cc.feedtune.android.core.EpisodeDocument
import cc.feedtune.android.core.TextCue
import cc.feedtune.android.core.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CirrusLyricTimelineTest {
    @Test fun emptyAndUntimedDocumentsHaveNoTimedSelection() {
        for (cues in listOf(emptyList(), listOf(TextCue("Untimed")))) {
            val timeline = CirrusLyricTimeline(cues)

            assertTrue(timeline.plain)
            assertTrue(cirrusLyricGaps(cues).isEmpty())
            assertEquals(CirrusLyricSelection(0, emptySet()), timeline.at(0))
            assertEquals(CirrusLyricSelection(0, emptySet()), timeline.at(60_000))
        }
    }

    @Test fun contiguousLinesUseInclusiveStartsAndExclusiveEnds() {
        val timeline = CirrusLyricTimeline(listOf(
            TextCue("First", 1_000, 2_000),
            TextCue("Second", 2_000, 3_000),
        ))

        assertFalse(timeline.plain)
        assertEquals(CirrusLyricSelection(0, emptySet()), timeline.at(999))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(1_000))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(1_999))
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(2_000))
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(2_999))
        // Cirrus keeps the last line lit after the final endpoint.
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(3_000))
    }

    @Test fun missingEndsExpireAtTheNextDistinctStartIncludingSimultaneousLines() {
        val cues = listOf(
            TextCue("First voice", 1_000),
            TextCue("Second voice", 1_000),
            TextCue("Next", 10_000, 11_000),
        )
        val timeline = CirrusLyricTimeline(cues)

        assertEquals(CirrusLyricSelection(0, setOf(0, 1)), timeline.at(9_999))
        assertEquals(CirrusLyricSelection(2, setOf(2)), timeline.at(10_000))
        assertTrue("An inferred endpoint is not evidence of silence", cirrusLyricGaps(cues).isEmpty())
    }

    @Test fun chronologicalLookupKeepsOriginalIndicesAndExcludesUntimedRows() {
        val timeline = CirrusLyricTimeline(listOf(
            TextCue("Untimed heading"),
            TextCue("Later", 3_000, 5_000),
            TextCue("Early", 1_000, 4_000),
            TextCue("Simultaneous", 1_000, 2_000),
        ))

        assertEquals(CirrusLyricSelection(2, setOf(2, 3)), timeline.at(1_000))
        assertEquals(CirrusLyricSelection(2, setOf(2)), timeline.at(2_000))
        assertEquals(CirrusLyricSelection(2, setOf(1, 2)), timeline.at(3_000))
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(4_000))
    }

    @Test fun overlappingLinesRemainHighlightedUntilTheirOwnEnds() {
        val timeline = CirrusLyricTimeline(listOf(
            TextCue("Sustained", 1_000, 5_000),
            TextCue("Short", 2_000, 3_000),
            TextCue("Following", 4_000, 6_000),
        ))

        assertEquals(CirrusLyricSelection(0, setOf(0, 1)), timeline.at(2_000))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(3_000))
        assertEquals(CirrusLyricSelection(0, setOf(0, 2)), timeline.at(4_000))
        assertEquals(CirrusLyricSelection(2, setOf(2)), timeline.at(5_000))
    }

    @Test fun gapOf3999MillisecondsKeepsThePreviousLineLit() {
        val cues = listOf(
            TextCue("First", 0, 1_000),
            TextCue("Next", 4_999, 6_000),
        )
        val timeline = CirrusLyricTimeline(cues)

        assertTrue(cirrusLyricGaps(cues).isEmpty())
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(1_000))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(4_998))
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(4_999))
    }

    @Test fun gapOf4000MillisecondsAnchorsUpcomingLineUntilItsExactStart() {
        val cues = listOf(
            TextCue("First", 0, 1_000),
            TextCue("Next", 5_000, 6_000),
        )
        val timeline = CirrusLyricTimeline(cues)
        val gap = CirrusLyricGap(index = 1, fromMs = 1_000, toMs = 5_000)

        assertEquals(listOf(gap), cirrusLyricGaps(cues))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(999))
        assertEquals(CirrusLyricSelection(1, emptySet(), gap), timeline.at(1_000))
        assertEquals(CirrusLyricSelection(1, emptySet(), gap), timeline.at(4_999))
        assertEquals(CirrusLyricSelection(1, setOf(1)), timeline.at(5_000))
    }

    @Test fun absentOrInvalidRowEndsCannotEstablishAnInterlude() {
        for (end in listOf(-1L, 0L, 999L, 1_000L)) {
            val cues = listOf(
                TextCue("No valid end", 1_000, end),
                TextCue("Next", 10_000, 11_000),
            )

            assertTrue("endMs=$end", cirrusLyricGaps(cues).isEmpty())
            assertEquals(CirrusLyricSelection(0, setOf(0)), CirrusLyricTimeline(cues).at(9_000))
        }
    }

    @Test fun genuineWordEndsCanEstablishGapWithoutAnExplicitRowEnd() {
        val cues = listOf(
            TextCue("Sing now", startMs = 1_000, words = listOf(
                TimedWord("Sing", 1_000, 2_000),
                TimedWord("now", 2_100, 3_000),
            )),
            TextCue("Next", 7_000, 8_000),
        )
        val gap = CirrusLyricGap(1, 3_000, 7_000)
        val timeline = CirrusLyricTimeline(cues)

        assertEquals(listOf(gap), cirrusLyricGaps(cues))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(2_999))
        assertEquals(CirrusLyricSelection(1, emptySet(), gap), timeline.at(3_000))
    }

    @Test fun rowEndAtNextStartNeverBecomesGapEvenIfWordsFinishEarlier() {
        val cues = listOf(
            TextCue("Sing", 0, 10_000, words = listOf(TimedWord("Sing", 0, 1_000))),
            TextCue("Next", 10_000, 11_000),
        )

        assertTrue(cirrusLyricGaps(cues).isEmpty())
        assertEquals(CirrusLyricSelection(0, setOf(0)), CirrusLyricTimeline(cues).at(9_999))
    }

    @Test fun aLongerWordEndBlocksGapSuggestedByAShorterRowEnd() {
        val cues = listOf(
            TextCue("Sing", 0, 1_000, words = listOf(TimedWord("Sing", 0, 3_000))),
            TextCue("Next", 6_000, 7_000),
        )

        assertTrue("The real remaining gap is only 3000ms", cirrusLyricGaps(cues).isEmpty())
        assertNull(CirrusLyricTimeline(cues).at(4_000).interlude)
    }

    @Test fun invalidOrUnmatchedWordsCannotEstablishAnInterlude() {
        val invalidWords = listOf(
            listOf(TimedWord("Sing", -1, 2_000)),
            listOf(TimedWord("Sing", 2_000, 2_000)),
            listOf(TimedWord("Sing", 2_000, 1_000)),
            listOf(TimedWord("Missing", 1_000, 2_000)),
        )
        for (words in invalidWords) {
            val cues = listOf(
                TextCue("Sing", startMs = 1_000, words = words),
                TextCue("Next", 10_000, 11_000),
            )

            assertTrue("words=$words", cirrusLyricGaps(cues).isEmpty())
            assertNull(CirrusLyricTimeline(cues).at(9_000).interlude)
        }
    }

    @Test fun anEarlierOverlappingLineBlocksFalseSilenceAfterAShorterLine() {
        val cues = listOf(
            TextCue("Still singing", 0, 7_000),
            TextCue("Short response", 1_000, 2_000),
            TextCue("Next", 8_000, 9_000),
        )

        assertTrue(cirrusLyricGaps(cues).isEmpty())
        assertEquals(CirrusLyricSelection(0, setOf(0)), CirrusLyricTimeline(cues).at(6_000))
    }

    @Test fun aRealGapStartsOnlyAfterAllOverlappingLinesEnd() {
        val cues = listOf(
            TextCue("Still singing", 0, 7_000),
            TextCue("Short response", 1_000, 2_000),
            TextCue("Next", 11_000, 12_000),
        )
        val gap = CirrusLyricGap(2, 7_000, 11_000)
        val timeline = CirrusLyricTimeline(cues)

        assertEquals(listOf(gap), cirrusLyricGaps(cues))
        assertEquals(CirrusLyricSelection(0, setOf(0)), timeline.at(6_999))
        assertEquals(CirrusLyricSelection(2, emptySet(), gap), timeline.at(7_000))
    }

    @Test fun simultaneousLineOfUnknownLengthBlocksAnOtherwiseApparentGap() {
        val cues = listOf(
            TextCue("Unknown voice", 1_000),
            TextCue("Known voice", 1_000, 2_000),
            TextCue("Next", 10_000, 11_000),
        )

        assertTrue(cirrusLyricGaps(cues).isEmpty())
        assertEquals(CirrusLyricSelection(0, setOf(0)), CirrusLyricTimeline(cues).at(9_000))
    }

    @Test fun anUntimedSeparatorDoesNotSupplyEvidenceOfSilence() {
        val cues = listOf(
            TextCue("First", 0, 1_000),
            TextCue("Untimed section"),
            TextCue("Next", 10_000, 11_000),
        )

        assertTrue(cirrusLyricGaps(cues).isEmpty())
        assertNull(CirrusLyricTimeline(cues).at(9_000).interlude)
    }

    @Test fun callerConvertsPlaybackToDocumentTimeWithoutShiftingHelperEndpoints() {
        for (offset in listOf(-1_500L, 1_500L)) {
            val document = EpisodeDocument(
                episodeId = "offset-contract",
                offsetMs = offset,
                cues = listOf(TextCue("First", 1_000, 2_000), TextCue("Next", 6_000, 7_000)),
            )
            val timeline = CirrusLyricTimeline(document.cues)
            val gap = CirrusLyricGap(1, 2_000, 6_000)
            val playbackAtNextLine = 6_000 + offset

            // This documents the caller's contract, not a UI integration assertion:
            // helpers accept document time; subtraction happens once outside them.
            assertEquals(listOf(gap), cirrusLyricGaps(document.cues))
            assertEquals(CirrusLyricSelection(1, emptySet(), gap),
                timeline.at(playbackAtNextLine - 1 - document.offsetMs))
            assertEquals(CirrusLyricSelection(1, setOf(1)),
                timeline.at(playbackAtNextLine - document.offsetMs))
        }
    }

    @Test fun piecesPreserveWordTimesWithoutInventingDurationsForPunctuation() {
        val cue = TextCue("—Sing, now!", 1_000, 2_700, words = listOf(
            TimedWord("Sing", 1_100, 2_100),
            TimedWord("now", 2_300, 2_600),
        ))
        val pieces = cirrusLyricPieces(cue, layout(cue.text), timedWordSpans(cue))

        assertEquals(listOf(
            1_000L to 1_000L, // Leading punctuation is not assigned a fake word duration.
            1_100L to 2_100L,
            2_100L to 2_100L, // Comma and space hold the preceding genuine endpoint.
            2_300L to 2_600L,
            2_600L to 2_600L,
        ), pieces.map { it.startMs to it.endMs })
        assertTrue(pieces.all { it.runs.isNotEmpty() })
        assertTrue(pieces.flatMap { it.runs }.all { it.bounds.width > 0f && it.bounds.height > 0f })
    }

    @Test fun onlyShortNotesHeldForAtLeastOneSecondGetLongNoteTreatment() {
        val cue = TextCue("A B hey long", 1_000, 5_200, words = listOf(
            TimedWord("A", 1_000, 1_999),
            TimedWord("B", 2_000, 3_000),
            TimedWord("hey", 3_100, 4_100),
            TimedWord("long", 4_200, 5_200),
        ))
        val notes = cirrusLyricPieces(cue, layout(cue.text), timedWordSpans(cue))
            .filter { it.endMs > it.startMs }

        assertEquals(listOf(false, true, true, false), notes.map { it.longNote })
    }

    @Test fun aTimedPieceKeepsSeparateDrawableRunsAcrossLineBreaks() {
        val cue = TextCue("AB\nCD", 1_000, 2_000, words = listOf(TimedWord("AB\nCD", 1_000, 2_000)))
        val textLayout = layout(cue.text)
        val piece = cirrusLyricPieces(cue, textLayout, timedWordSpans(cue)).single()

        assertEquals(2, textLayout.lineCount)
        assertEquals(1_000L to 2_000L, piece.startMs to piece.endMs)
        assertEquals(2, piece.runs.size)
        assertTrue(piece.runs.all { !it.rtl && it.bounds.width > 0f })
        assertTrue(piece.runs[0].bounds.bottom <= piece.runs[1].bounds.top + .01f)
    }

    @Test fun aTimedPieceKeepsOppositeTextDirectionsInSeparateRuns() {
        val cue = TextCue("abc אבג", 1_000, 2_000, words = listOf(TimedWord("abc אבג", 1_000, 2_000)))
        val piece = cirrusLyricPieces(cue, layout(cue.text), timedWordSpans(cue)).single()

        assertEquals(listOf(false, true), piece.runs.map { it.rtl })
        assertTrue(piece.runs.all { it.bounds.width > 0f && it.bounds.height > 0f })
    }

    @Test fun noWordTimingOrUnmatchedWordsProduceNoHighlightPieces() {
        val textLayout = layout("Sing")
        val cues = listOf(
            TextCue("Sing", 1_000, 2_000),
            TextCue("Sing", 1_000, 2_000, words = listOf(TimedWord("Missing", 1_000, 2_000))),
        )

        for (cue in cues) assertTrue(cirrusLyricPieces(cue, textLayout, timedWordSpans(cue)).isEmpty())
    }

    @Test fun distantJumpsDoNotRequireTheTargetToHaveBeenMeasured() {
        assertEquals(600f, cirrusLyricJumpOffset(0, 3, 1_000, true, null)!!, .001f)
        assertEquals(-600f, cirrusLyricJumpOffset(12, 1, 1_000, true, null)!!, .001f)
    }

    @Test fun nearbyInitialAndSuppressedTransitionsDoNotStartJumpEffects() {
        for (anchor in 3..7) assertNull(cirrusLyricJumpOffset(5, anchor, 1_000, true, null))
        assertNull(cirrusLyricJumpOffset(-1, 20, 1_000, true, null))
        assertNull(cirrusLyricJumpOffset(20, -1, 1_000, true, null))
        // The caller suppresses animation on geometry resets, reduced motion and backgrounding.
        assertNull(cirrusLyricJumpOffset(0, 20, 1_000, false, 900f))
        assertNull(cirrusLyricJumpOffset(0, 20, 0, true, null))
    }

    @Test fun measuredJumpDisplacementWinsButStaysWithinSixtyPercentOfViewport() {
        assertEquals(125f, cirrusLyricJumpOffset(0, 10, 1_000, true, 125f)!!, .001f)
        assertEquals(-125f, cirrusLyricJumpOffset(10, 0, 1_000, true, -125f)!!, .001f)
        assertEquals(600f, cirrusLyricJumpOffset(0, 10, 1_000, true, 2_000f)!!, .001f)
        assertEquals(-600f, cirrusLyricJumpOffset(10, 0, 1_000, true, -2_000f)!!, .001f)
        // An interrupted slide can have zero or opposite-signed measured displacement.
        assertEquals(0f, cirrusLyricJumpOffset(0, 10, 1_000, true, 0f)!!, .001f)
        assertEquals(-50f, cirrusLyricJumpOffset(0, 10, 1_000, true, -50f)!!, .001f)
    }

    @Test fun invalidGeometryCannotPoisonTheJumpAnimation() {
        for (delta in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertEquals(300f, cirrusLyricJumpOffset(0, 10, 500, true, delta)!!, .001f)
            assertEquals(-300f, cirrusLyricJumpOffset(10, 0, 500, true, delta)!!, .001f)
        }
    }

    @Test fun heldWordGlowStartsAtItsRealTimeAndReleasesInSixHundredMilliseconds() {
        val cue = TextCue("Ah", 1_000, 4_000, words = listOf(TimedWord("Ah", 1_000, 3_000)))
        val piece = cirrusLyricPieces(cue, layout(cue.text), timedWordSpans(cue)).single()

        assertEquals(0f, cirrusLyricGrow(piece, 999, true), .0001f)
        assertEquals(0f, cirrusLyricGrow(piece, 1_000, true), .0001f)
        assertEquals(.70710677f, cirrusLyricGrow(piece, 2_000, true), .0001f)
        assertEquals(1f, cirrusLyricGrow(piece, 3_000, true), .0001f)
        assertEquals(.5f, cirrusLyricGrow(piece, 3_300, true), .0001f)
        assertEquals(0f, cirrusLyricGrow(piece, 3_600, true), .0001f)
        assertEquals(0f, cirrusLyricGrow(piece, 30_000, true), .0001f)
        // Seeking back derives a fresh envelope; the release never latches on the piece.
        assertEquals(0f, cirrusLyricGrow(piece, 0, true), .0001f)
        assertEquals(.70710677f, cirrusLyricGrow(piece, 2_000, true), .0001f)
    }

    @Test fun glowRejectsShortDurationsLongTextAndUntimedPunctuationAndRespectsReducedMotion() {
        val cue = TextCue("A B long!", 1_000, 6_000, words = listOf(
            TimedWord("A", 1_000, 1_999),
            TimedWord("B", 2_000, 3_000),
            TimedWord("long", 3_500, 5_500),
        ))
        val pieces = cirrusLyricPieces(cue, layout(cue.text), timedWordSpans(cue))

        assertTrue(pieces.any { it.longNote })
        for (piece in pieces) {
            val middle = piece.startMs + (piece.endMs - piece.startMs) / 2
            assertEquals(0f, cirrusLyricGrow(piece, middle, false), .0001f)
            if (piece.longNote) assertTrue(cirrusLyricGrow(piece, middle, true) > 0f)
            else assertEquals(0f, cirrusLyricGrow(piece, middle, true), .0001f)
        }
    }

    // Use real shaping and bidi/line layout. Assertions avoid font-dependent pixel snapshots.
    private fun layout(text: String): TextLayoutResult = TextMeasurer(
        defaultFontFamilyResolver = createFontFamilyResolver(RuntimeEnvironment.getApplication()),
        defaultDensity = Density(1f),
        defaultLayoutDirection = LayoutDirection.Ltr,
        cacheSize = 0,
    ).measure(
        text = text,
        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 24.sp, lineHeight = 32.sp),
        constraints = Constraints(maxWidth = 600),
    )
}
