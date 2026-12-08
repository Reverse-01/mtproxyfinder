package app.mtproxyfinder

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/** Hands a downloaded APK to Android's package installer. */
object UpdateInstaller {

    /**
     * Opens the system installer for [apk]. Returns false when the platform
     * refused (missing provider, no installer activity), so the caller can fall
     * back to the GitHub release page instead of pretending the install started.
     */
    fun install(context: Context, apk: File): Boolean {
        if (!apk.isFile) return false
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Reads the identity Android would enforce at install time from [apk] itself:
     * its package name, versionCode and signing certificate. Returns null when the
     * archive cannot be parsed, belongs to another app, or is signed by a key the
     * installed copy does not carry (Android would refuse such an install).
     *
     * [ReleaseGate] then decides from this identity alone: the pinned certificate
     * is the trust anchor and the archive's own versionCode must increase. Nothing
     * from the release page takes part in the decision.
     */
    fun inspectArtifact(context: Context, apk: File): ApkIdentity? {
        if (!apk.isFile) return null
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = manager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return null
        if (archive.packageName != context.packageName) return null
        val installed = runCatching { manager.getPackageInfo(context.packageName, flags) }
            .getOrNull() ?: return null
        val remoteSigners = signers(archive)
        val localSigners = signers(installed)
        // Android only replaces an app when the new package carries a signer the
        // installed app already has; that certificate is also the one the update is
        // authorised by, so it is the one the gate must compare to the pinned key.
        val authorising = authorisingSigner(remoteSigners, localSigners) ?: return null
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            archive.versionCode.toLong()
        }
        return ApkIdentity(
            versionCode = versionCode.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
            signerSha256 = certificateSha256(authorising),
        )
    }

    /**
     * The certificate Android would authorise the update by: the first remote signer
     * the installed app already carries. A package can carry several signers, and
     * only an overlapping one permits the install, so taking merely the first signer
     * would compare the wrong certificate against the pinned key.
     */
    fun authorisingSigner(remoteSigners: List<ByteArray>, installedSigners: List<ByteArray>): ByteArray? =
        remoteSigners.firstOrNull { remote -> installedSigners.any { it.contentEquals(remote) } }

    /** SHA-256 of the DER certificate bytes, as `apksigner --print-certs` reports it. */
    fun certificateSha256(certificate: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(certificate)
            .joinToString("") { "%02x".format(it) }

    private fun signers(info: PackageInfo): List<ByteArray> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }

    /** Fallback when a direct install is impossible or the user prefers the page. */
    fun openReleasePage(context: Context, url: String): Boolean {
        if (url.isBlank()) return false
        return try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    private const val APK_MIME = "application/vnd.android.package-archive"
}
