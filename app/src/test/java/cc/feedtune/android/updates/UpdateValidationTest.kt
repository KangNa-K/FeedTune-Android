package cc.feedtune.android.updates

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], application = android.app.Application::class)
class UpdateValidationTest {
    private fun json() = JSONObject().put("versionCode", 3).put("versionName", "0.3.0")
        .put("apkUrl", "https://example.com/FeedTune.apk").put("sha256", "ab".repeat(32)).put("size", 1234)
    private val manifest get() = UpdateManifest.parse(json().toString())

    @Test fun manifestRoundTripsAndUsesNumericVersionCode() {
        assertEquals(manifest, UpdateManifest.parse(manifest.toJson()))
        assertEquals(3L, manifest.versionCode)
        assertEquals(26, manifest.minSdk)
        assertEquals(100L, UpdateManifest.parse(json().put("versionCode", 100).put("versionName", "0.1").toString()).versionCode)
    }

    @Test fun malformedMissingFractionalAndOutOfRangeManifestValuesAreRejected() {
        val invalid = listOf(
            "broken", "{}", json().put("versionCode", 0).toString(), json().put("versionCode", 3.5).toString(),
            json().put("versionName", " ").toString(), json().put("size", MAX_UPDATE_SIZE + 1).toString(),
            json().put("size", -1).toString(), json().put("sha256", "1234").toString(),
            json().put("minSdk", -1).toString(), json().put("minSdk", 4294967296L).toString(),
        )
        invalid.forEach { assertTrue(it, runCatching { UpdateManifest.parse(it) }.isFailure) }
    }

    @Test fun updateTransportRejectsHttpCredentialsAndFragments() {
        listOf("http://example.com/update.json", "file:///tmp/update.json", "https://user:pass@example.com/a", "https://example.com/a#b", "").forEach {
            assertTrue(it, runCatching { secureUpdateUrl(it) }.isFailure)
        }
        assertEquals("https://example.com/update.json", secureUpdateUrl(" https://example.com/update.json "))
        assertTrue(runCatching { UpdateManifest.parse(json().put("apkUrl", "http://example.com/a.apk").toString()) }.isFailure)
    }

    @Suppress("DEPRECATION")
    private fun info(code: Int = 3, signer: String = "aa", pkg: String = "cc.feedtune.android") = PackageInfo().apply {
        packageName = pkg; versionCode = code; versionName = "0.3.0"
        signatures = arrayOf(Signature(signer))
        applicationInfo = ApplicationInfo().apply { minSdkVersion = 26 }
    }

    @Test fun onlyNewerPackagesWithMatchingMetadataAndSignerAreAccepted() {
        validateUpdatePackage(info(), info(2), manifest, 27)
        listOf(info(2), info(4), info(signer = "bb"), info(pkg = "other.app"), info().apply { versionName = "fake" },
            info().apply { signatures = emptyArray() }, info().apply { applicationInfo!!.minSdkVersion = 28 }).forEach { archive ->
            assertTrue(runCatching { validateUpdatePackage(archive, info(2), manifest, 27) }.isFailure)
        }
    }

    @Test fun signerOrderIsIrrelevantButEverySignerMustMatch() {
        @Suppress("DEPRECATION")
        val current = info(2).apply { signatures = arrayOf(Signature("aa"), Signature("bb")) }
        @Suppress("DEPRECATION")
        val next = info().apply { signatures = arrayOf(Signature("bb"), Signature("aa")) }
        validateUpdatePackage(next, current, manifest, 27)
        assertTrue(runCatching { validateUpdatePackage(info(), current, manifest, 27) }.isFailure)
    }
}
