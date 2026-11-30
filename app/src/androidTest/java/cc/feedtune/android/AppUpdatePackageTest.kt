package cc.feedtune.android

import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.feedtune.android.updates.UpdateManifest
import cc.feedtune.android.updates.validateUpdatePackage
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AppUpdatePackageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Suppress("DEPRECATION")
    @Test fun actualAndroidSigningInfoAcceptsMatchingCertificatesAndRejectsMissingOnes() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val manager = context.packageManager
        val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val archive = manager.getPackageArchiveInfo(installed.applicationInfo!!.sourceDir, PackageManager.GET_SIGNING_CERTIFICATES)!!
        val manifest = UpdateManifest(installed.longVersionCode + 1, "test-update", "https://example.com/update.apk", "ab".repeat(32), 1234)
        archive.longVersionCode = manifest.versionCode
        archive.versionName = manifest.versionName
        validateUpdatePackage(archive, installed, manifest, Build.VERSION.SDK_INT)
        archive.signingInfo = null
        assertTrue(runCatching { validateUpdatePackage(archive, installed, manifest, Build.VERSION.SDK_INT) }.isFailure)
    }
    @Test fun updateProviderOnlyGrantsFilesInsideUpdateCache() {
        val update = File(File(context.cacheDir, "updates").apply { mkdirs() }, "provider-test.apk")
        val unrelated = File(context.cacheDir, "private-test.txt")
        try {
            update.writeText("fixture"); unrelated.writeText("private")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", update)
            assertEquals("content", uri.scheme)
            assertTrue(runCatching { FileProvider.getUriForFile(context, "${context.packageName}.updates", unrelated) }.isFailure)
        } finally { update.delete(); unrelated.delete() }
    }
}
