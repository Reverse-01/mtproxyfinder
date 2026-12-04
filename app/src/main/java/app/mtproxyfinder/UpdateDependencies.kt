package app.mtproxyfinder

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Seam between the updater and its network/Android implementation, mirroring
 * [ScanDependencies]: production uses the defaults, UI tests replace them with
 * fakes so the whole update flow runs offline.
 */
data class UpdateDependencies(
    val repo: String = BuildConfig.UPDATE_REPO,
    val currentVersion: String = BuildConfig.VERSION_NAME,
    val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    val check: suspend () -> UpdateCheck = {
        withContext(Dispatchers.IO) {
            // A check only reports a published release; the install decision is
            // made after the download from the APK's own identity (see [ReleaseGate]).
            UpdateClient(repo, currentVersion).check()
        }
    },
    val download: suspend (Context, AppUpdate, (Int) -> Unit) -> File = { context, update, onProgress ->
        withContext(Dispatchers.IO) {
            val directory = File(context.cacheDir, "updates").apply { mkdirs() }
            // The version comes from the release tag; downloadFileName strips it to
            // a safe leaf name so a hostile tag cannot escape this directory.
            UpdateClient(repo, currentVersion).download(
                update,
                File(directory, UpdateChecker.downloadFileName(update.version)),
                onProgress,
            )
        }
    },
    /**
     * Reads the downloaded package's own identity (signer + versionCode) so the
     * gate decides on what Android would actually install, not on channel text.
     */
    val inspectArtifact: (Context, File) -> ApkIdentity? = { context, file ->
        UpdateInstaller.inspectArtifact(context, file)
    },
    /** Injectable clock so the six-hour auto-check throttle is testable. */
    val now: () -> Long = System::currentTimeMillis,
)
