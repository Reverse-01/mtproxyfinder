package app.mtproxyfinder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate that decides whether a downloaded package may be installed. Its only
 * inputs are the identity read from the APK (signer certificate + versionCode)
 * and the installed versionCode: the release body, tag and asset name cannot
 * influence the decision because there is no parameter for them.
 */
class ReleaseGateTest {

    private val pinned = ReleaseGate.PINNED_SIGNER_SHA256

    @Test
    fun anApkSignedByThePinnedKeyWithAHigherVersionCodeIsInstallable() {
        assertEquals(
            ArtifactVerdict.Installable(18),
            ReleaseGate.evaluate(installedVersionCode = 17, identity = ApkIdentity(18, pinned)),
        )
        assertEquals(
            "an unknown installed code still requires a valid archive code",
            ArtifactVerdict.Installable(18),
            ReleaseGate.evaluate(installedVersionCode = 0, identity = ApkIdentity(18, pinned)),
        )
    }

    @Test
    fun anApkSignedByAnotherKeyIsRejected() {
        val verdict = ReleaseGate.evaluate(17, ApkIdentity(18, "f".repeat(64)))

        assertTrue("another signer must fail closed: $verdict", verdict is ArtifactVerdict.Rejected)
        assertTrue((verdict as ArtifactVerdict.Rejected).reason.contains("گواهی"))
    }

    @Test
    fun aPackageWithoutAReadableSignatureIsRejected() {
        for (signer in listOf(null, "", "   ", "not-a-digest", "0".repeat(63))) {
            val verdict = ReleaseGate.evaluate(17, ApkIdentity(18, signer))
            assertTrue("signer=$signer must fail closed", verdict is ArtifactVerdict.Rejected)
        }
    }

    @Test
    fun anUnreadablePackageIsRejected() {
        assertTrue(
            ReleaseGate.evaluate(17, null) is ArtifactVerdict.Rejected,
        )
    }

    @Test
    fun aMissingOrInvalidVersionCodeIsRejected() {
        for (code in listOf(null, 0, -1)) {
            val verdict = ReleaseGate.evaluate(17, ApkIdentity(code, pinned))
            assertTrue("code=$code must fail closed", verdict is ArtifactVerdict.Rejected)
        }
    }

    @Test
    fun anEqualOrOlderVersionCodeIsNotNewer() {
        assertEquals(
            "an equal versionCode cannot install over itself",
            ArtifactVerdict.NotNewer,
            ReleaseGate.evaluate(17, ApkIdentity(17, pinned)),
        )
        assertEquals(
            "an older versionCode cannot install over a newer build",
            ArtifactVerdict.NotNewer,
            ReleaseGate.evaluate(18, ApkIdentity(17, pinned)),
        )
    }

    @Test
    fun theCertificateComparedToThePinIsTheOneAndroidWouldAuthorise() {
        val installed = "installed-key".toByteArray()
        val stranger = "unrelated-key".toByteArray()
        val matching = ByteArray(32) { 7 }

        val chosen = UpdateInstaller.authorisingSigner(
            remoteSigners = listOf(stranger, matching),
            installedSigners = listOf(installed, matching),
        )

        assertArrayEquals(
            "a co-signed package must be judged by the signer the installed app carries",
            matching,
            chosen,
        )
        assertEquals(
            UpdateInstaller.certificateSha256(matching),
            UpdateInstaller.certificateSha256(chosen!!),
        )
        assertNull(
            "no overlapping signer means Android would refuse the install",
            UpdateInstaller.authorisingSigner(listOf(stranger), listOf(installed)),
        )
    }

    @Test
    fun onlyThePinnedCertificateIsAccepted() {
        assertTrue(ReleaseGate.acceptsSigner(pinned))
        assertTrue(
            "the digest is hex and case-insensitive",
            ReleaseGate.acceptsSigner(pinned.uppercase()),
        )
        assertFalse(ReleaseGate.acceptsSigner(null))
        assertFalse(ReleaseGate.acceptsSigner(""))
        assertFalse(ReleaseGate.acceptsSigner("f".repeat(64)))
    }

    @Test
    fun extremeVersionCodesAreHandledWithoutOverflow() {
        assertEquals(
            "the largest representable versionCode is installable",
            ArtifactVerdict.Installable(Int.MAX_VALUE),
            ReleaseGate.evaluate(Int.MAX_VALUE - 1, ApkIdentity(Int.MAX_VALUE, pinned)),
        )
        assertEquals(
            "the largest representable versionCode cannot install over itself",
            ArtifactVerdict.NotNewer,
            ReleaseGate.evaluate(Int.MAX_VALUE, ApkIdentity(Int.MAX_VALUE, pinned)),
        )
        for (code in listOf(Int.MIN_VALUE, -2)) {
            assertTrue(
                "code=$code must be rejected, not installed",
                ReleaseGate.evaluate(17, ApkIdentity(code, pinned)) is ArtifactVerdict.Rejected,
            )
        }
    }

    @Test
    fun aDowngradeIsNeverInstallableHoweverLargeTheGap() {
        for (installed in listOf(18, 19, 1_000, Int.MAX_VALUE)) {
            assertEquals(
                "installed=$installed must not accept an older package",
                ArtifactVerdict.NotNewer,
                ReleaseGate.evaluate(installed, ApkIdentity(18, pinned)),
            )
        }
    }

    @Test
    fun thePinnedDigestIsMatchedExactlyAfterNormalisation() {
        assertTrue("surrounding whitespace and case are normalised", ReleaseGate.acceptsSigner("  ${pinned.uppercase()}  "))
        assertFalse("a truncated digest is not the pin", ReleaseGate.acceptsSigner(pinned.dropLast(1)))
        assertFalse("a longer digest is not the pin", ReleaseGate.acceptsSigner(pinned + "0"))
        assertFalse("a digest with an inner space is not the pin", ReleaseGate.acceptsSigner(pinned.take(32) + " " + pinned.drop(32)))
    }

    @Test
    fun everyRejectionCarriesAUserFacingReason() {
        val verdicts = listOf(
            ReleaseGate.evaluate(17, null),
            ReleaseGate.evaluate(17, ApkIdentity(18, null)),
            ReleaseGate.evaluate(17, ApkIdentity(18, "f".repeat(64))),
            ReleaseGate.evaluate(17, ApkIdentity(null, pinned)),
        )

        verdicts.forEach { verdict ->
            assertTrue("expected a rejection: $verdict", verdict is ArtifactVerdict.Rejected)
            assertTrue((verdict as ArtifactVerdict.Rejected).reason.isNotBlank())
        }
    }
}
