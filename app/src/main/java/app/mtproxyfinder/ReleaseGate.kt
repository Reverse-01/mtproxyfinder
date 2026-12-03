package app.mtproxyfinder

/**
 * Identity of a downloaded package, read from the APK itself by
 * [UpdateInstaller.inspectArtifact]: the versionCode Android would install and
 * the SHA-256 of the certificate that signed it. Nothing here comes from the
 * release page, its body or the asset name.
 */
data class ApkIdentity(
    val versionCode: Int?,
    val signerSha256: String?,
)

/** What the installer may do with a downloaded package. */
sealed interface ArtifactVerdict {
    /** Signed by the pinned key and strictly newer than the installed build. */
    data class Installable(val versionCode: Int) : ArtifactVerdict

    /**
     * Authentic but not newer than what is installed. Android refuses such a
     * package, so the UI reports the up-to-date state instead of an error.
     */
    data object NotNewer : ArtifactVerdict

    /** Never installable; [reason] is shown to the user. */
    data class Rejected(val reason: String) : ArtifactVerdict
}

/**
 * Decides whether a downloaded package may be installed. The trust anchor is the
 * certificate pinned in the build; the ordering check uses the versionCode read
 * from the same APK. A package from another key, without a readable signature or
 * versionCode, or not strictly newer than the installed build is never offered.
 */
object ReleaseGate {

    /** SHA-256 of the signing certificate every accepted build must carry. */
    const val PINNED_SIGNER_SHA256 =
        "262081e42eff13bbc59e1ed365954df46e2827e54f5a568722942ec0b0efd94c"

    /** True only for the certificate this channel is pinned to. */
    fun acceptsSigner(signerSha256: String?): Boolean =
        normalise(signerSha256) == PINNED_SIGNER_SHA256

    /**
     * [installedVersionCode] is the versionCode of the running app (0 when it is
     * unknown, e.g. an offline probe). Every missing input fails closed: no
     * signature, no versionCode or an unreadable package can never be installed.
     */
    fun evaluate(installedVersionCode: Int, identity: ApkIdentity?): ArtifactVerdict {
        if (identity == null) {
            return ArtifactVerdict.Rejected(
                "هویت بستهٔ دریافتی خوانده نشد؛ نصب پیشنهاد نمی‌شود",
            )
        }
        if (normalise(identity.signerSha256) == null) {
            return ArtifactVerdict.Rejected(
                "امضای بستهٔ دریافتی خوانده نشد؛ نصب پیشنهاد نمی‌شود",
            )
        }
        if (!acceptsSigner(identity.signerSha256)) {
            return ArtifactVerdict.Rejected(
                "امضای بستهٔ دریافتی با گواهی تأییدشدهٔ کانال هم‌خوان نیست",
            )
        }
        val versionCode = identity.versionCode
        if (versionCode == null || versionCode <= 0) {
            return ArtifactVerdict.Rejected(
                "versionCode بستهٔ دریافتی معتبر نیست؛ نصب پیشنهاد نمی‌شود",
            )
        }
        if (installedVersionCode > 0 && versionCode <= installedVersionCode) {
            return ArtifactVerdict.NotNewer
        }
        return ArtifactVerdict.Installable(versionCode)
    }

    private fun normalise(digest: String?): String? {
        val value = digest?.trim()?.lowercase().orEmpty()
        if (value.isEmpty()) return null
        val isHex = value.all { it in '0'..'9' || it in 'a'..'f' }
        return value.takeIf { it.length == 64 && isHex }
    }
}
