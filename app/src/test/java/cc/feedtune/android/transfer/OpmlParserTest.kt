package cc.feedtune.android.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class OpmlParserTest {
    private val parser = OpmlParser()

    private fun parse(xml: String): OpmlDocument = parser.parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    private fun document(outlines: String): String = "<opml version='2.0'><body>$outlines</body></opml>"
    private fun outline(url: String): String = "<outline xmlUrl='${url.replace("&", "&amp;").replace("'", "&apos;")}'/>"

    private fun rejects(xml: String, messagePart: String): OpmlParseException {
        val exception = assertThrows(OpmlParseException::class.java) { parse(xml) }
        assertTrue("Expected '$messagePart' in '${exception.message}'", exception.message.orEmpty().contains(messagePart))
        return exception
    }

    @Test fun nestedOutlinesAndAttributeCasePreserveEncounterOrderAndIgnoreHtmlUrls() {
        val result = parse("""
            <?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0"><head><title>我的订阅</title>
              <outline xmlUrl="https://head.example/ignore"/>
            </head><body>
              <outline text="播客" htmlUrl="https://folder.example/">
                <outline text="第一条" type="rss" xmlUrl="https://one.example/feed" htmlUrl="https://one.example/"/>
                <outline text="下一组"><outline xmlurl="http://two.example/feed"/></outline>
              </outline>
              <outline XMLURL="https://three.example/feed"/>
              <outline htmlUrl="https://website.example/"/>
            </body></opml>
        """.trimIndent())
        assertEquals(listOf("https://one.example/feed", "http://two.example/feed", "https://three.example/feed"), result.urls)
        assertEquals(0, result.duplicateCount)
        assertEquals(0, result.invalidCount)
        assertEquals(listOf("第一条", null, null), result.subscriptions.map { it.title })
    }

    @Test fun deduplicatesUsingFeedIdentityWhileKeepingFirstRequestUrlAndSignedQuery() {
        val first = "HTTPS://Example.COM:443///show///?z=3&a=2&a=1#player"
        val local = "https://old.example/multi-user/feed/123.xml?token=old%2Fsignature"
        val result = parse(document(listOf(
            first, "https://example.com/show?a=1&a=2&z=3", local,
            "http://new.example/api/feed/123.xml?token=new", "http://audio.ximalaya.com/feed",
            "https://audio.ximalaya.com/feed", "https://example.com/other",
        ).joinToString("") { outline(it) }))
        assertEquals(listOf(
            "https://example.com///show///?z=3&a=2&a=1", local,
            "http://audio.ximalaya.com/feed", "https://example.com/other",
        ), result.urls)
        assertEquals(3, result.duplicateCount)
        assertEquals(0, result.invalidCount)
    }

    @Test fun invalidAndCredentialUrlsAreCountedWithoutDiscardingValidSubscriptions() {
        val invalid = listOf(
            "", "  ", "not a url", "/relative/feed", "ftp://example.com/feed", "file:///tmp/feed",
            "https://", "https:///example.com/feed", "https://example.com:99999/feed",
            "https://bad host.example/feed", "https://example.com/%GG", "https://example.com/feed?q=%GG",
            "https://example.com\\evil/feed", "https://user:secret@example.com/feed",
            "https://user@example.com/feed", "https://:secret@example.com/feed", "https://@example.com/feed",
            "https://u%73er:p%40ss@example.com/feed",
        )
        val result = parse(document(
            outline("https://first.example/feed") + invalid.joinToString("") { outline(it) } +
                "<outline htmlUrl='https://ignored.example/'/>" +
                "<outline xmlUrl='https://example.com/a&#10;b'/>" +
                outline("http://last.example/feed") + outline("https://first.example/feed"),
        ))
        assertEquals(listOf("https://first.example/feed", "http://last.example/feed"), result.urls)
        assertEquals(invalid.size + 1, result.invalidCount)
        assertEquals(1, result.duplicateCount)
    }

    @Test fun unicodeHostPathAndQueryAreAcceptedAndDeduplicatedAgainstEncodedForm() {
        val result = parse(document(
            outline("https://例子.测试/播客/节目.xml?关键词=你好&语言=中文") +
                outline("https://xn--fsqu00a.xn--0zwm56d/%E6%92%AD%E5%AE%A2/%E8%8A%82%E7%9B%AE.xml?%E8%AF%AD%E8%A8%80=%E4%B8%AD%E6%96%87&%E5%85%B3%E9%94%AE%E8%AF%8D=%E4%BD%A0%E5%A5%BD"),
        ))
        assertEquals(listOf(
            "https://xn--fsqu00a.xn--0zwm56d/%E6%92%AD%E5%AE%A2/%E8%8A%82%E7%9B%AE.xml?%E5%85%B3%E9%94%AE%E8%AF%8D=%E4%BD%A0%E5%A5%BD&%E8%AF%AD%E8%A8%80=%E4%B8%AD%E6%96%87",
        ), result.urls)
        assertEquals(1, result.duplicateCount)
        assertEquals(0, result.invalidCount)
    }

    @Test fun emptyNoSubscriptionsAndWrongFormatHaveClearChineseErrors() {
        rejects("", "空")
        rejects(" \n\t", "空")
        listOf("<opml/>", document(""), document("<outline text='分组'/>"),
            document("<outline htmlUrl='https://example.com/'/>"),
            "<opml><head>${outline("https://example.com/feed")}</head></opml>",
        ).forEach { rejects(it, "没有有效") }
        rejects(document(outline("https://user:secret@example.com/feed")), "1 个无效")
        rejects("<html><body>${outline("https://example.com/feed")}</body></html>", "根节点")
    }

    @Test fun rejectsDtdEvenIfUnusedOrEncodedAsUtf16AndNeverResolvesExternalEntities() {
        val valid = document(outline("https://example.com/feed"))
        listOf(
            "<!DOCTYPE opml>",
            "<!DOCTYPE opml SYSTEM 'http://127.0.0.1:9/never-fetch'>",
            "<!DOCTYPE opml [<!ENTITY secret SYSTEM 'file:///etc/passwd'>]>",
            "<!DOCTYPE opml [<!ENTITY a '123'><!ENTITY b '&a;&a;'>]>",
            "<!DOCTYPE opml [<!ENTITY % remote SYSTEM 'http://127.0.0.1:9/never-fetch'>%remote;]>",
        ).forEach { doctype -> rejects(doctype + valid, "DTD") }
        val utf16 = "<?xml version='1.0' encoding='UTF-16'?><!DOCTYPE opml>$valid"
        val exception = assertThrows(OpmlParseException::class.java) {
            parser.parse(ByteArrayInputStream(utf16.toByteArray(Charsets.UTF_16)))
        }
        assertTrue(exception.message.orEmpty().contains("DTD"))
    }

    @Test fun rejectsUndefinedEntitiesButAcceptsBuiltInEscapesAndCharacterReferences() {
        val valid = outline("https://example.com/feed?a=1&b=2")
        rejects(document("<outline text='&unknown;'/>$valid"), "XML")
        rejects(document("<outline xmlUrl='https://example.com/&unknown;'/>"), "XML")
        rejects(document("$valid<outline>&unknown;</outline>"), "XML")
        val result = parse(document("<outline xmlUrl='https://example.com/&#x4E2D;&#25991;?a=1&amp;b=2'/>"))
        assertEquals(listOf("https://example.com/%E4%B8%AD%E6%96%87?a=1&b=2"), result.urls)
    }

    @Test fun malformedTailRejectsWholeDocumentAfterAValidSubscription() {
        val valid = outline("https://example.com/feed")
        listOf(
            "<opml><body>$valid<outline>",
            "<opml><body>$valid</opml>",
            document(valid) + "<opml/>",
            document(valid) + "garbage",
        ).forEach { rejects(it, "XML") }
    }

    @Test fun byteLimitAcceptsExactlyFourMiBAndRejectsOneByteMoreIncludingTrailingWhitespace() {
        val prefix = "<opml><head><title>中文</title></head><body>"
        val suffix = outline("https://example.com/feed") + "</body></opml>"
        val maxBytes = 4 * 1024 * 1024
        val exact = prefix + " ".repeat(maxBytes - (prefix + suffix).toByteArray(Charsets.UTF_8).size) + suffix
        assertEquals(maxBytes, exact.toByteArray(Charsets.UTF_8).size)
        assertEquals(listOf("https://example.com/feed"), parse(exact).urls)
        rejects("$exact ", "4 MiB")
        rejects(exact.replace("</head>", "</head> "), "4 MiB")
    }

    @Test fun depthLimitIncludesRootAndBodyAndRejectsIgnoredSubtreesToo() {
        val valid = outline("https://example.com/feed")
        // opml + body + 61 folders + leaf = 64 elements.
        assertEquals(1, parse(document("<outline>".repeat(61) + valid + "</outline>".repeat(61))).urls.size)
        rejects(document("<outline>".repeat(62) + valid + "</outline>".repeat(62)), "64")
        rejects("<opml><head>" + "<x>".repeat(63) + "</x>".repeat(63) +
            "</head><body>$valid</body></opml>", "64")
    }

    @Test fun subscriptionLimitIncludesDuplicatesAndInvalidUrlsRatherThanUniqueResults() {
        val unique = (1..500).joinToString("") { outline("https://example.com/feed/$it") }
        assertEquals(500, parse(document(unique)).urls.size)
        rejects(document(unique + outline("https://extra.example/feed")), "500")

        val duplicate = outline("https://example.com/feed")
        val repeated = parse(document(duplicate.repeat(500)))
        assertEquals(1, repeated.urls.size)
        assertEquals(499, repeated.duplicateCount)
        rejects(document(duplicate.repeat(501)), "500")

        val mixed = duplicate + outline("not a url").repeat(499)
        assertEquals(499, parse(document(mixed)).invalidCount)
        rejects(document(mixed + outline("not a url")), "500")
        val folders = "<outline text='分组'/>".repeat(501)
        assertEquals(1, parse(document(folders + duplicate)).urls.size)
    }

    @Test fun callerRetainsStreamOwnershipOnSuccessFailureAndIoErrors() {
        class TrackingStream(xml: String) : ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)) {
            var closed = false
            override fun close() { closed = true; super.close() }
        }
        val good = TrackingStream(document(outline("https://example.com/feed")))
        assertEquals(1, parser.parse(good).urls.size)
        assertFalse(good.closed)
        val bad = TrackingStream("<opml>")
        assertThrows(OpmlParseException::class.java) { parser.parse(bad) }
        assertFalse(bad.closed)
        val cause = IOException("read failed")
        val failure = object : java.io.InputStream() {
            override fun read(): Int = throw cause
        }
        val exception = assertThrows(OpmlParseException::class.java) { parser.parse(failure) }
        assertTrue(exception.message.orEmpty().contains("读取"))
        assertEquals(cause, exception.cause)
    }

    @Test fun parserCanBeReusedWithoutLeakingPreviousCounts() {
        val url = outline("https://example.com/feed")
        assertEquals(1, parse(document(url + url)).duplicateCount)
        rejects("<opml>", "XML")
        assertEquals(OpmlDocument(listOf(OpmlSubscription("https://example.com/feed", null))), parse(document(url)))
    }
}
