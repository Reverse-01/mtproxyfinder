package app.mtproxyfinder

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Drives the in-app updater through the real activity: check, download with
 * progress, and the hand-off to the package installer. The fakes stand in for
 * GitHub, so the flow is deterministic and offline; PNGs land in
 * app/build/ui-screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdateUiTest {

    private lateinit var app: Application
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("scan_cache_v1", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("update_state", Context.MODE_PRIVATE).edit().clear().commit()
        resetFileProviderRoots()
        AppDependencies.scan = ScanDependencies(
            fetch = { awaitCancellation() },
            testProxies = { emptyFlow() },
            verifyProxies = { emptyFlow() },
            revalidate = { awaitCancellation() },
        )
    }

    @After
    fun tearDown() {
        if (this::controller.isInitialized) {
            runCatching { controller.pause().stop().destroy() }
            runCatching { controller.get().viewModelStore.clear() }
        }
        AppDependencies.scan = ScanDependencies()
        AppDependencies.update = UpdateDependencies()
    }

    @Test
    fun offersTheNewReleaseThenDownloadsItAndOpensTheInstaller() {
        val downloaded = File(app.cacheDir, "updates/mtproxyfinder-2.4.apk")
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { _, _, onProgress ->
                onProgress(40)
                onProgress(100)
                downloaded.parentFile?.mkdirs()
                downloaded.writeBytes(APK_HEADER)
                downloaded
            },
        )
        setAutoConnect(false)
        launch()

        awaitStatus(R.string.update_available, "2.4")
        assertEquals(
            activity.getString(R.string.update_install, "2.4"),
            installButton().text.toString(),
        )
        assertEquals(View.VISIBLE, installButton().visibility)
        assertEquals(View.VISIBLE, notes().visibility)
        assertEquals(View.GONE, progress().visibility)
        capture("update-01-available.png")

        installButton().performClick()
        idle()

        awaitStatus(R.string.update_ready, "2.4")
        assertEquals(
            activity.getString(R.string.update_install_ready, "2.4"),
            installButton().text.toString(),
        )
        val started = shadowOf(app).nextStartedActivity
        assertNotNull("the package installer was never opened", started)
        assertEquals(Intent.ACTION_VIEW, started?.action)
        assertEquals("application/vnd.android.package-archive", started?.type)
        assertTrue(
            "the installer must receive a content:// grant, not a file path: ${started?.data}",
            started?.data.toString().orEmpty().startsWith("content://app.mtproxyfinder.updates/"),
        )
        assertTrue("the downloaded package is missing", downloaded.exists())
        capture("update-02-ready.png")
    }

    @Test
    fun downloadingShowsDeterminateProgressAndKeepsTheCardUsable() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { context, _, onProgress ->
                onProgress(35)
                gate.await()
                val file = File(context.cacheDir, "updates/mtproxyfinder-2.4.apk")
                    .apply { parentFile?.mkdirs() }
                file.writeBytes(APK_HEADER)
                file
            },
        )
        setAutoConnect(false)
        launch()
        awaitStatus(R.string.update_available, "2.4")

        installButton().performClick()
        idle()

        awaitStatusText(activity.getString(R.string.update_progress, 35))
        assertEquals(View.VISIBLE, progress().visibility)
        assertEquals(35, progress().progress)
        assertEquals(View.GONE, installButton().visibility)
        assertEquals(false, checkButton().isEnabled)
        capture("update-03-downloading.png")

        gate.complete(Unit)
        idle()
        awaitStatus(R.string.update_ready, "2.4")
    }

    @Test
    fun reportsUpToDateWithoutOfferingAnInstall() {
        installUpdates(check = { UpdateCheck.UpToDate })
        setAutoConnect(false)
        launch()

        awaitStatus(R.string.update_up_to_date, "2.3")
        assertEquals(View.GONE, installButton().visibility)
        assertEquals(View.GONE, releaseButton().visibility)
        assertTrue(checkButton().isEnabled)
        capture("update-04-up-to-date.png")
    }

    @Test
    fun aFailedCheckExplainsWhyAndKeepsRetryAvailable() {
        var checks = 0
        installUpdates(
            check = {
                checks++
                UpdateCheck.Failed("اتصال به GitHub برقرار نشد")
            },
        )
        setAutoConnect(false)
        launch()

        awaitStatusText(activity.getString(R.string.update_failed, "اتصال به GitHub برقرار نشد"))
        assertTrue(checkButton().isEnabled)
        assertEquals(activity.getString(R.string.update_check), checkButton().text.toString())
        assertEquals(1, checks)

        checkButton().performClick()
        idle()
        assertTrue("a manual retry must run again", checks >= 2)
        assertEquals(View.GONE, installButton().visibility)
        capture("update-05-failed.png")
    }

    @Test
    fun aReleaseWithoutAnApkOpensTheReleasePageInstead() {
        installUpdates(
            check = {
                UpdateCheck.Available(RELEASE.copy(apkUrl = null, apkName = "", sizeBytes = 0))
            },
        )
        setAutoConnect(false)
        launch()

        awaitStatus(R.string.update_available, "2.4")
        assertEquals(View.GONE, installButton().visibility)
        assertEquals(View.VISIBLE, releaseButton().visibility)

        releaseButton().performClick()
        idle()

        val started = shadowOf(app).nextStartedActivity
        assertNotNull("the release page was never opened", started)
        assertEquals(Intent.ACTION_VIEW, started?.action)
        assertEquals(RELEASE.releaseUrl, started?.data.toString())
    }

    @Test
    fun anUnconfiguredChannelExplainsItselfWithoutTouchingGitHub() {
        AppDependencies.update = UpdateDependencies(
            repo = "",
            currentVersion = "2.4",
            check = { error("an unconfigured channel must not call GitHub") },
            download = { _, _, _ -> error("no download expected") },
        )
        setAutoConnect(false)
        launch()
        idle()

        assertEquals(activity.getString(R.string.update_channel_missing), status().text.toString())
        assertEquals(View.GONE, checkButton().visibility)
        assertEquals(View.GONE, installButton().visibility)
        assertEquals(View.GONE, releaseButton().visibility)
        capture("update-06-unconfigured.png")
    }

    @Test
    fun aFailedCheckIsRetriedOnTheNextLaunchInsteadOfWaitingSixHours() {
        var checks = 0
        installUpdates(
            check = {
                checks++
                UpdateCheck.Failed("اتصال به GitHub برقرار نشد")
            },
        )
        setAutoConnect(false)
        launch()

        awaitStatusText(activity.getString(R.string.update_failed, "اتصال به GitHub برقرار نشد"))
        assertEquals(1, checks)
        assertFalse(
            "a failed check must not start the six-hour window",
            updatePrefs().contains("last_check_at"),
        )

        controller.recreate()
        activity = controller.get()
        idle()
        assertTrue(
            "the automatic check must run again after a failure",
            await { checks >= 2 },
        )
    }

    @Test
    fun aCompletedCheckIsNotRepeatedWithinTheSixHourWindow() {
        var checks = 0
        installUpdates(
            check = {
                checks++
                UpdateCheck.UpToDate
            },
        )
        setAutoConnect(false)
        launch()

        awaitStatus(R.string.update_up_to_date, "2.3")
        assertEquals(1, checks)
        assertTrue(updatePrefs().contains("last_check_at"))

        controller.recreate()
        activity = controller.get()
        idle()
        Thread.sleep(200)
        idle()
        assertEquals("a completed check within six hours must stay cached", 1, checks)
    }

    @Test
    fun aPackageSignedByAnotherKeyIsRejectedBeforeTheInstaller() {
        val downloaded = File(app.cacheDir, "updates/mtproxyfinder-2.4.apk")
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { _, _, onProgress ->
                onProgress(100)
                downloaded.parentFile?.mkdirs()
                downloaded.writeBytes(APK_HEADER)
                downloaded
            },
            identity = { _, _ -> ApkIdentity(versionCode = 18, signerSha256 = "f".repeat(64)) },
        )
        setAutoConnect(false)
        launch()
        awaitStatus(R.string.update_available, "2.4")

        installButton().performClick()
        idle()

        awaitStatusText(
            activity.getString(
                R.string.update_failed,
                "امضای بستهٔ دریافتی با گواهی تأییدشدهٔ کانال هم‌خوان نیست",
            ),
        )
        assertEquals("a package from another signer must not be offered", View.GONE, installButton().visibility)
        assertNull("the installer must not be opened", shadowOf(app).nextStartedActivity)
        assertFalse("the mismatched package must be removed", downloaded.exists())
    }

    @Test
    fun anAuthenticPackageWithTheInstalledVersionCodeIsReportedAsUpToDate() {
        val downloaded = File(app.cacheDir, "updates/mtproxyfinder-2.4.apk")
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { _, _, onProgress ->
                onProgress(100)
                downloaded.parentFile?.mkdirs()
                downloaded.writeBytes(APK_HEADER)
                downloaded
            },
            // Same certificate as the channel, but not a higher versionCode.
            identity = { _, _ -> ApkIdentity(17, ReleaseGate.PINNED_SIGNER_SHA256) },
        )
        setAutoConnect(false)
        launch()
        awaitStatus(R.string.update_available, "2.4")

        installButton().performClick()
        idle()

        awaitStatus(R.string.update_up_to_date, "2.3")
        assertEquals(
            "a package that does not raise the versionCode must not offer an install",
            View.GONE,
            installButton().visibility,
        )
        assertNull("the installer must not be opened", shadowOf(app).nextStartedActivity)
        assertFalse("the non-newer package must be removed", downloaded.exists())
    }

    @Test
    fun aDownloadThatFailsVerificationIsReportedWithoutOfferingAnInstall() {
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { _, _, _ -> throw IOException("چک‌سام فایل دریافتی با ریلیز هم‌خوان نیست") },
        )
        setAutoConnect(false)
        launch()
        awaitStatus(R.string.update_available, "2.4")

        installButton().performClick()
        idle()

        awaitStatusText(
            activity.getString(R.string.update_failed, "چک‌سام فایل دریافتی با ریلیز هم‌خوان نیست"),
        )
        assertEquals(View.GONE, installButton().visibility)
        assertNull("no installer may open for an unverified package", shadowOf(app).nextStartedActivity)
        capture("update-07-verification-failed.png")
    }

    @Test
    fun anInstallRequestForADeletedPackageFailsSafelyInsteadOfOpeningTheInstaller() {
        val downloaded = File(app.cacheDir, "updates/mtproxyfinder-2.4.apk")
        installUpdates(
            check = { UpdateCheck.Available(RELEASE) },
            download = { _, _, onProgress ->
                onProgress(100)
                downloaded.parentFile?.mkdirs()
                downloaded.writeBytes(APK_HEADER)
                downloaded
            },
        )
        setAutoConnect(false)
        launch()
        awaitStatus(R.string.update_available, "2.4")
        installButton().performClick()
        idle()
        awaitStatus(R.string.update_ready, "2.4")
        // Consume the first hand-off (READY opens the installer once), then drop
        // the package before the user presses install again (a cleaner or a
        // low-storage pass can remove it).
        assertNotNull("the ready package must be handed to the installer", shadowOf(app).nextStartedActivity)
        assertTrue(downloaded.delete())

        installButton().performClick()
        idle()

        awaitStatusText(
            activity.getString(R.string.update_failed, "بستهٔ دریافتی پیدا نشد؛ دوباره دریافت کن"),
        )
        assertNull("a missing package must not reach the installer", shadowOf(app).nextStartedActivity)
    }

    // ------------------------------------------------------------------ helpers

    private fun installUpdates(
        check: suspend () -> UpdateCheck,
        download: suspend (Context, AppUpdate, (Int) -> Unit) -> File =
            { _, _, _ -> error("no download expected") },
        // The fake package Android would report: pinned key and a newer code.
        identity: (Context, File) -> ApkIdentity? =
            { _, _ -> ApkIdentity(18, ReleaseGate.PINNED_SIGNER_SHA256) },
    ) {
        AppDependencies.update = UpdateDependencies(
            repo = "Linux01/MTProxyFinder",
            currentVersion = "2.3",
            currentVersionCode = 17,
            check = check,
            download = download,
            inspectArtifact = identity,
            now = { System.currentTimeMillis() },
        )
    }

    private fun setAutoConnect(enabled: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit().putBoolean("auto_connect", enabled).commit()
    }

    private fun launch() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun updatePrefs() =
        app.getSharedPreferences("update_state", Context.MODE_PRIVATE)

    /** Pumps the main looper until [condition] holds or four seconds pass. */
    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun awaitStatus(res: Int, version: String) =
        awaitStatusText(activity.getString(res, version))

    private fun awaitStatusText(expected: String) {
        val deadline = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (status().text.toString() == expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, status().text.toString())
    }

    /**
     * FileProvider keeps its resolved root strategy in a static map keyed by
     * authority, while Robolectric hands every test method a fresh cacheDir. Left
     * alone, the second test in this class asks FileProvider to serve a file under
     * the first test's root and gets "Failed to find configured root". The app has
     * one cacheDir per process, so this reset is test-only isolation.
     */
    private fun resetFileProviderRoots() {
        runCatching {
            val cache = FileProvider::class.java.getDeclaredField("sCache")
            cache.isAccessible = true
            (cache.get(null) as MutableMap<*, *>).clear()
        }
    }

    private fun status(): TextView = activity.findViewById(R.id.update_status)
    private fun notes(): TextView = activity.findViewById(R.id.update_notes)
    private fun progress(): LinearProgressIndicator = activity.findViewById(R.id.update_progress)
    private fun checkButton(): MaterialButton = activity.findViewById(R.id.update_check_button)
    private fun installButton(): MaterialButton = activity.findViewById(R.id.update_install_button)
    private fun releaseButton(): MaterialButton = activity.findViewById(R.id.update_release_button)

    private fun capture(name: String) {
        idle()
        val metrics = activity.resources.displayMetrics
        val bitmap = Bitmap.createBitmap(metrics.widthPixels, metrics.heightPixels, Bitmap.Config.ARGB_8888)
        activity.window.decorView.draw(Canvas(bitmap))
        val directory = File("build/ui-screenshots").apply { mkdirs() }
        val file = File(directory, name)
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        assertTrue("screenshot was not written: $file", file.length() > 0)
    }

    private companion object {
        val APK_HEADER = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08, 0x00)
        val RELEASE = AppUpdate(
            version = "2.4",
            releaseUrl = "https://github.com/Linux01/MTProxyFinder/releases/tag/v2.4",
            apkUrl = "https://github.com/Linux01/MTProxyFinder/releases/download/v2.4/mtproxyfinder-2.4.apk",
            apkName = "mtproxyfinder-2.4.apk",
            sizeBytes = 6_106_842,
            notes = "تأیید چندمنبعی و آپدیتر درونی",
            sha256 = "27ea7a87ce2b9d189cea2c7f8c185517964e7b3542f1bade9eee259e53ac7e85",
        )
    }
}
