package cc.feedtune.android.accounts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** All grants and credentials in these fixtures are synthetic; no network transport is used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XiaoyuzhouAudioClientTest {
    private val eid = "0123456789abcdef01234567"
    private val account = XiaoyuzhouAccount("fixture-access", "fixture-refresh", "fixture-device")
    private val full = "https://pmedia.xyzcdn.net/show/full.m4a?auth_key=fixture"
    private val preview = "https://media.xyzcdn.net/preview.m4a"

    private fun response(json: JSONObject, status: Int = 200) = AccountResponse(status, Headers.headersOf(), json)
    private fun detail(row: JSONObject) = response(JSONObject().put("data", row))
    private fun paid() = JSONObject().put("eid", eid).put("status", "NORMAL").put("payType", "PAY_EPISODE")
        .put("isPrivateMedia", true).put("enclosure", JSONObject().put("url", preview))
        .put("media", JSONObject().put("source", JSONObject().put("mode", "PRIVATE").put("key", "show/full.m4a")))
    private fun publicRow() = paid().put("isPrivateMedia", false)
        .put("media", JSONObject().put("source", JSONObject().put("mode", "PUBLIC").put("url", preview)))
    private fun grant() = JSONObject().put("key", "show/full.m4a").put("ttl", 14400).put("url", full)
    private fun trial(type: String) = JSONObject().put("type", type).put("segment", preview)
    private fun client(block: suspend (Request) -> AccountResponse) =
        XiaoyuzhouAudioClient(AccountTransport { block(it) }, XiaoyuzhouContentBudget(0))

    @Test fun purchasedPrivateEpisodeRequiresFreshAccountGrantAndNeverReturnsCataloguePreview() = runBlocking {
        val paths = mutableListOf<String>()
        val client = client { request ->
            assertEquals("api.xiaoyuzhoufm.com", request.url.host)
            assertEquals("fixture-access", request.header("x-jike-access-token"))
            assertEquals("fixture-device", request.header("x-jike-device-id"))
            assertNull(request.header("x-jike-refresh-token"))
            assertEquals("GET", request.method)
            assertEquals(eid, request.url.queryParameter("eid"))
            paths += request.url.encodedPath
            if (paths.size == 1) detail(paid()) else {
                assertEquals("false", request.url.queryParameter("dubbing"))
                detail(grant())
            }
        }
        assertEquals(AccountContentOutcome.Available(full), client.resolve(account, eid))
        assertEquals(listOf("/v1/episode/get", "/v1/private-media/get"), paths)
    }

    @Test fun unpurchasedEpisodeWithPublicUrlAndPurchaseLookingFlagsStillNeedsServerGrant() = runBlocking {
        var grants = 0
        val client = client { request ->
            if (request.url.encodedPath == "/v1/episode/get")
                detail(publicRow().put("isPurchased", true).put("isOwned", true))
            else { grants++; response(JSONObject(), 403) }
        }
        assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
        assertEquals(1, grants)
    }

    @Test fun partialTrialIncludingFreeLabelCannotBeReturnedAsCompleteAudio() = runBlocking {
        for (payType in listOf("PAY_EPISODE", "FREE")) {
            val client = client { request ->
                if (request.url.encodedPath == "/v1/episode/get") detail(publicRow().put("payType", payType)
                    .put("trial", trial("PARTIAL_ALLOWED").put("from", 0).put("to", 60).put("fullDuration", 3600)))
                else response(JSONObject(), 403)
            }
            assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
        }
    }

    @Test fun buyerCanResolveFullPrivateGrantEvenWhenEpisodeDetailAdvertisesTrial() = runBlocking {
        val client = client { request ->
            if (request.url.encodedPath == "/v1/episode/get") detail(publicRow().put("trial", trial("PARTIAL_ALLOWED")))
            else detail(grant())
        }
        assertEquals(AccountContentOutcome.Available(full), client.resolve(account, eid))
    }

    @Test fun everyPlaybackRechecksPermissionInsteadOfReusingAnEarlierGrant() = runBlocking {
        var grants = 0
        val client = client { request ->
            if (request.url.encodedPath == "/v1/episode/get") detail(paid())
            else if (grants++ == 0) detail(grant()) else response(JSONObject(), 403)
        }
        assertEquals(AccountContentOutcome.Available(full), client.resolve(account, eid))
        assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
        assertEquals(2, grants)
    }

    @Test fun explicitAllAllowedSupportsStringAndObjectSegmentsWithoutChangingPaidMetadata() = runBlocking {
        for (segment in listOf<Any>(full, JSONObject().put("url", full))) {
            var calls = 0
            val row = publicRow().put("trial", trial("ALL_ALLOWED").put("segment", segment)
                .put("from", 0).put("to", 3600).put("fullDuration", 3600))
            val client = client { calls++; detail(row) }
            assertEquals(AccountContentOutcome.Available(full), client.resolve(account, eid))
            assertEquals(1, calls)
            assertEquals("PAY_EPISODE", row.getString("payType"))
        }
    }

    @Test fun allAllowedWithoutSegmentCanUseExplicitPublicFullSource() = runBlocking {
        val row = publicRow().put("trial", JSONObject().put("type", "ALL_ALLOWED"))
        row.getJSONObject("media").getJSONObject("source").put("url", full)
        assertEquals(AccountContentOutcome.Available(full), client { detail(row) }.resolve(account, eid))
    }

    @Test fun contradictoryAllAllowedRangeOrUnknownTrialNeverAuthorizesPublicUrl() = runBlocking {
        val trials = listOf(trial("ALL_ALLOWED").put("from", 10),
            trial("ALL_ALLOWED").put("to", 60).put("fullDuration", 3600),
            trial("NOT_ALLOWED"), trial("NEW_UNKNOWN_VALUE"), JSONObject(), "ALL_ALLOWED")
        for (trial in trials) {
            val client = client { request ->
                if (request.url.encodedPath == "/v1/episode/get") detail(publicRow().put("trial", trial))
                else response(JSONObject(), 403)
            }
            assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
        }
    }

    @Test fun absentPayTypeCannotMakePaidUriPlayableFromAnUnqualifiedUrl() = runBlocking {
        val row = publicRow().apply { remove("payType") }
        val client = client { request ->
            if (request.url.encodedPath == "/v1/episode/get") detail(row) else response(JSONObject(), 403)
        }
        assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
    }

    @Test fun explicitlyFreePublicFullAudioDoesNotNeedPrivateMediaLookup() = runBlocking {
        var calls = 0
        val row = publicRow().put("payType", "FREE")
        assertEquals(AccountContentOutcome.Available(preview), client { calls++; detail(row) }.resolve(account, eid))
        assertEquals(1, calls)
    }

    @Test fun privateFlagStillRequiresGrantDespiteAllAllowedTrial() = runBlocking {
        var calls = 0
        val client = client { request ->
            calls++
            if (request.url.encodedPath == "/v1/episode/get") detail(paid().put("trial", trial("ALL_ALLOWED")))
            else detail(grant())
        }
        assertEquals(AccountContentOutcome.Available(full), client.resolve(account, eid))
        assertEquals(2, calls)
    }

    @Test fun expiredOrRestrictedAccountAtEitherEndpointKeepsTypedFailure() = runBlocking {
        for (failureAtDetail in listOf(true, false)) {
            for ((status, expected) in listOf(401 to AccountContentOutcome.LoginRequired,
                403 to AccountContentOutcome.Forbidden, 412 to AccountContentOutcome.Forbidden,
                429 to AccountContentOutcome.RateLimited(null), 500 to AccountContentOutcome.NetworkFailure)) {
                val client = client { request ->
                    if (!failureAtDetail && request.url.encodedPath == "/v1/episode/get") detail(paid())
                    else response(JSONObject(), status)
                }
                assertEquals(expected, client.resolve(account, eid))
            }
        }
    }

    @Test fun missingLoginAndInvalidEpisodeAreRejectedWithoutRequests() = runBlocking {
        val client = client { error("No request expected") }
        assertEquals(AccountContentOutcome.LoginRequired, client.resolve(null, eid))
        assertEquals(AccountContentOutcome.LoginRequired, client.resolve(account.copy(accessToken = ""), eid))
        assertEquals(AccountContentOutcome.UnrecognizedSource, client.resolve(account, "$eid&other=1"))
    }

    @Test fun detailMismatchAndDeletedEpisodesCannotObtainMedia() = runBlocking {
        val wrong = paid().put("eid", "111111111111111111111111")
        assertEquals(AccountContentOutcome.InvalidResponse, client { detail(wrong) }.resolve(account, eid))
        var calls = 0
        assertEquals(AccountContentOutcome.Forbidden,
            client { calls++; detail(paid().put("status", "DELETED")) }.resolve(account, eid))
        assertEquals(1, calls)
    }

    @Test fun malformedOrExpiredPrivateGrantIsNeverReplacedWithPreview() = runBlocking {
        val grants = listOf(
            grant().put("ttl", 0), grant().put("ttl", -1), grant().put("ttl", "14400"), grant().put("ttl", 0.5),
            grant().put("key", "wrong/full.m4a"), grant().apply { remove("key") },
            grant().apply { remove("url") }, grant().put("url", "http://pmedia.xyzcdn.net/full"),
            grant().put("url", "https://token:secret@pmedia.xyzcdn.net/full"),
            grant().put("url", "https://pmedia.xyzcdn.net:444/full"),
            grant().put("eid", "111111111111111111111111"),
        )
        for (grant in grants) {
            val client = client { request ->
                if (request.url.encodedPath == "/v1/episode/get") detail(paid()) else detail(grant)
            }
            assertEquals(AccountContentOutcome.InvalidResponse, client.resolve(account, eid))
        }
    }

    @Test fun privateEndpointCannotReturnExplicitTrialOrTheKnownPreviewAsFullAudio() = runBlocking {
        for (grant in listOf(grant().put("trial", trial("PARTIAL_ALLOWED")), grant().put("url", preview))) {
            val client = client { request ->
                if (request.url.encodedPath == "/v1/episode/get") detail(paid().put("trial", trial("PARTIAL_ALLOWED")))
                else detail(grant)
            }
            assertEquals(AccountContentOutcome.Forbidden, client.resolve(account, eid))
        }
    }

    @Test fun missingOrBusinessErrorGrantIsInvalidAndNeverFallsBackToPreview() = runBlocking {
        for (root in listOf(JSONObject().put("data", JSONObject.NULL), JSONObject().put("code", 123),
            JSONObject().put("success", false).put("data", grant()))) {
            val client = client { request ->
                if (request.url.encodedPath == "/v1/episode/get") detail(paid()) else response(root)
            }
            assertEquals(AccountContentOutcome.InvalidResponse, client.resolve(account, eid))
        }
    }

    @Test fun cancellationPropagatesAndNetworkErrorsStayRetryable() = runBlocking {
        try { client { throw CancellationException("fixture") }.resolve(account, eid); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(AccountContentOutcome.NetworkFailure, client { throw IOException("fixture") }.resolve(account, eid))
    }

    @Test fun datasourceErrorMessagesRetainTypedFailureWithoutLeakingUrlsOrCredentials() {
        assertEquals(full, AccountContentOutcome.Available(full).requireXiaoyuzhouAudioUrl())
        for (outcome in listOf(AccountContentOutcome.LoginRequired, AccountContentOutcome.Forbidden,
            AccountContentOutcome.Absent, AccountContentOutcome.UnrecognizedSource,
            AccountContentOutcome.RateLimited(30), AccountContentOutcome.NetworkFailure, AccountContentOutcome.InvalidResponse)) {
            val error = assertThrows(XiaoyuzhouAudioException::class.java) { outcome.requireXiaoyuzhouAudioUrl() }
            assertEquals(outcome, error.outcome)
            assertFalse(error.message.orEmpty().isBlank())
            assertFalse(error.message.orEmpty().contains("fixture"))
            assertFalse(error.message.orEmpty().contains("https://"))
        }
    }
}
