package cc.feedtune.android.text

import org.junit.Assert.*
import org.junit.Test

class DescriptionChapterParserTest {
    @Test fun podcastTimelineSupportsMinutesHoursBulletsAndChineseTitles() {
        val chapters = DescriptionChapterParser.parse("""
            凹凸电波 · 本期简介
            时间轴
            • 00:00 开场
            12:34 话题一
            1:02:03 话题二
            120:05 加长内容
        """.trimIndent(), 8_000_000)
        assertEquals(listOf(0L, 754_000L, 3_723_000L, 7_205_000L), chapters.map { it.startMs })
        assertEquals(listOf("开场", "话题一", "话题二", "加长内容"), chapters.map { it.title })
        assertEquals(listOf(754_000L, 3_723_000L, 7_205_000L, 8_000_000L), chapters.map { it.endMs })
    }

    @Test fun htmlShowNotesRetainBlockBoundariesAndDecodeEntities() {
        val description = "<p>时间轴</p><p><a href='https://example.com?t=99'>00:00</a>&nbsp;开场 &amp; 嘉宾</p>" +
            "<div>03:25 第二段<br/>1:00:01 最后一段</div><script>01:00 隐藏内容</script>"
        val chapters = DescriptionChapterParser.parse(description, 4_000_000)
        assertEquals(listOf("开场 & 嘉宾", "第二段", "最后一段"), chapters.map { it.title })
        assertEquals(listOf(0L, 205_000L, 3_601_000L), chapters.map { it.startMs })
    }

    @Test fun invalidAndOutOfDurationTimestampsDoNotProducePartialMatches() {
        val description = "00:60 秒数错误\n1:60:02 分钟错误\n1234:00 过长\n1:02:03:04 多段\n" +
            "00:01\n00:59 有效\n01:00 等于结尾\n01:01 超出结尾"
        val chapters = DescriptionChapterParser.parse(description, 60_000)
        assertEquals(listOf("有效"), chapters.map { it.title })
        assertEquals(59_000L, chapters.single().startMs)
    }

    @Test fun sortsAndDeduplicatesStartsWithoutInventingZeroChapter() {
        val chapters = DescriptionChapterParser.parse("02:00 第二章\n00:30 第一章\n00:30 重复\n03:00 最后", 240_000)
        assertEquals(listOf(30_000L, 120_000L, 180_000L), chapters.map { it.startMs })
        assertEquals("第一章", chapters.first().title)
        assertEquals(listOf(120_000L, 180_000L, 240_000L), chapters.map { it.endMs })
    }

    @Test fun firstTimestampSuffixMatchesIosAndDoesNotSplitTitleAtOtherTimes() {
        val chapter = DescriptionChapterParser.parse("时间轴 · 01:23 从 02:30 开始讨论", 100_000).single()
        assertEquals("从 02:30 开始讨论", chapter.title)
        assertEquals(83_000L, chapter.startMs)
    }

    @Test fun waitsForKnownDurationThenIncludesOnlyPlayableChapters() {
        val description = "00:00 开篇\r00:30 中段\r01:00 尾声"
        assertTrue(DescriptionChapterParser.parse(description, 0).isEmpty())
        assertEquals(listOf("开篇", "中段"), DescriptionChapterParser.parse(description, 60_000).map { it.title })
        assertEquals(listOf("开篇", "中段", "尾声"), DescriptionChapterParser.parse(description, 120_000).map { it.title })
    }

    @Test fun plainDescriptionAndOversizedInputDoNotInventChapters() {
        assertTrue(DescriptionChapterParser.parse("欢迎收听本期节目", 120_000).isEmpty())
        assertTrue(DescriptionChapterParser.parse("x".repeat(MAX_DOCUMENT_BYTES + 1), 120_000).isEmpty())
    }

    @Test fun timestampLinksShareChapterValidationAndCanWorkBeforePlayback() {
        val text = "00:00 开场\n1:02:03 小时\n00:60 无效\n1:02:03:04 无效\n1234:00 无效"
        val links = DescriptionChapterParser.timestamps(text)
        assertEquals(listOf(0L, 3_723_000L), links.map { it.startMs })
        assertEquals(listOf("00:00", "1:02:03"), links.map { text.substring(it.range) })
        assertEquals(listOf(0L), DescriptionChapterParser.timestamps(text, 60_000).map { it.startMs })
    }

    @Test fun additionalIosBlockTagsKeepSeparateChaptersAndDiscardHiddenText() {
        val chapters = DescriptionChapterParser.parse("<article>00:00 开场</article><pre>00:10 主题</pre><hr/>00:20 尾声<noscript>00:25 隐藏</noscript>", 30_000)
        assertEquals(listOf("开场", "主题", "尾声"), chapters.map { it.title })
    }

    @Test fun inlineFormattingDoesNotBreakTimestampDigitsOrSplitWords() {
        val chapters = DescriptionChapterParser.parse("<p>00:<b>00</b> 开场</p><p>00:<a href='?t=10'>10</a> 时<i>间</i>轴</p>", 30_000)
        assertEquals(listOf("开场", "时间轴"), chapters.map { it.title })
        assertEquals(listOf(0L, 10_000L), chapters.map { it.startMs })
    }
}
