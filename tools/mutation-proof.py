import hashlib, os, subprocess, sys, json

ROOT = "/workspace/chats/4a5ac2fdb66b11e836c11345"
GRADLE = os.path.expanduser("~/tools/gradle-8.7/bin/gradle")
ENV = dict(os.environ)
jdk = [p for p in os.listdir(os.path.expanduser("~/tools")) if p.startswith("jdk-17")][0]
ENV["JAVA_HOME"] = os.path.join(os.path.expanduser("~/tools"), jdk)
ENV["PATH"] = ENV["JAVA_HOME"] + "/bin:" + ENV["PATH"]
ENV["ANDROID_HOME"] = os.path.expanduser("~/tools/android-sdk")

BASE = {}
for line in open("/tmp/baseline.sha256"):
    h, p = line.split()
    BASE[p] = h

MUTATIONS = [
    dict(id="M1-digest-check-removed", cat="digest mismatch",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''        val expected = update.sha256
        if (expected != null && UpdateChecker.fileSha256(part) != expected) {
            part.delete()
            throw IOException("چک‌سام فایل دریافتی با ریلیز هم‌خوان نیست")
        }
''',
         new='''        val expected = update.sha256
''',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.aPackageThatDoesNotMatchThePublishedDigestNeverReplacesAnExistingDownload",
                "app.mtproxyfinder.UpdateClientTest.aPackageThatDoesNotMatchThePublishedSha256IsRejected"]),
    dict(id="M2-json-parse-crash", cat="corrupt metadata",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return UpdateCheck.Failed("پاسخ GitHub قابل خواندن نبود")''',
         new='''        val root = runCatching { JSONObject(body) }.getOrThrow()''',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.malformedOrIncompleteMetadataAlwaysFailsClosedWithoutThrowing",
                "app.mtproxyfinder.UpdateFailurePathsTest.aResponseCutOffMidBodyFailsClosed"]),
    dict(id="M3-downgrade-check-removed", cat="downgrade",
         file="app/src/main/java/app/mtproxyfinder/ReleaseGate.kt",
         old='''        if (installedVersionCode > 0 && versionCode <= installedVersionCode) {
            return ArtifactVerdict.NotNewer
        }
''',
         new='',
         tests=["app.mtproxyfinder.ReleaseGateTest.aDowngradeIsNeverInstallableHoweverLargeTheGap",
                "app.mtproxyfinder.ReleaseGateTest.anEqualOrOlderVersionCodeIsNotNewer"]),
    dict(id="M4-http-status-unchecked", cat="HTTP 403/404/500 on the asset",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''            if (code !in 200..299) throw httpFailure(code)''',
         new='''            if (false && code !in 200..299) throw httpFailure(code)''',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.anHttp403OnTheAssetIsReportedAsRateLimitAndWritesNothing",
                "app.mtproxyfinder.UpdateFailurePathsTest.anHttp404OnTheAssetSaysTheFileIsMissing",
                "app.mtproxyfinder.UpdateFailurePathsTest.aServerErrorOnTheAssetIsReportedWithoutAnEnglishSocketMessage"]),
    dict(id="M5-timeout-mapping-removed", cat="timeout",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''                is java.net.SocketTimeoutException ->
                    IOException("زمان دریافت بسته به پایان رسید؛ اتصال کند یا ناپایدار است", e)
''',
         new='',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.aReadTimeoutOnTheAssetBecomesAGuidedError"]),
    dict(id="M6-size-check-removed", cat="half/truncated response",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''        if (update.sizeBytes > 0 && part.length() != update.sizeBytes) {''',
         new='''        if (false && update.sizeBytes > 0 && part.length() != update.sizeBytes) {''',
         tests=["app.mtproxyfinder.UpdateClientTest.aTruncatedDownloadIsRejected"]),
    dict(id="M7-remote-http-allowed", cat="non-HTTPS asset link",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''            "http" -> host.equals("localhost", ignoreCase = true) ||
                host == "127.0.0.1" || host == "::1"''',
         new='''            "http" -> true''',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.aPlainHttpAssetIsRefusedWithoutOpeningAConnection"]),
    dict(id="M8-invalid-versioncode-allowed", cat="invalid/negative versionCode",
         file="app/src/main/java/app/mtproxyfinder/ReleaseGate.kt",
         old='''        if (versionCode == null || versionCode <= 0) {''',
         new='''        if (versionCode == null) {''',
         tests=["app.mtproxyfinder.ReleaseGateTest.aMissingOrInvalidVersionCodeIsRejected",
                "app.mtproxyfinder.ReleaseGateTest.extremeVersionCodesAreHandledWithoutOverflow"]),
    dict(id="M9-file-name-unsanitised", cat="save path traversal",
         file="app/src/main/java/app/mtproxyfinder/UpdateChecker.kt",
         old='''        val safe = version
            .replace(Regex("[^A-Za-z0-9._-]"), "_")''',
         new='''        val safe = version
            .replace(Regex("\\u0000"), "_")''',
         tests=["app.mtproxyfinder.UpdateFailurePathsTest.aVersionTagCannotEscapeTheDownloadDirectory"]),
    dict(id="M10-gate-bypassed-in-viewmodel", cat="install blocked",
         file="app/src/main/java/app/mtproxyfinder/UpdateViewModel.kt",
         old='''                when (val verdict = ReleaseGate.evaluate(deps.currentVersionCode, identity)) {''',
         new='''                val forced: ArtifactVerdict = ArtifactVerdict.Installable(0)
                when (val verdict = forced) {''',
         tests=["app.mtproxyfinder.UpdateUiTest.aPackageByAnotherKeyIsRejectedBeforeTheInstaller"
                if False else
                "app.mtproxyfinder.UpdateUiTest.aPackageSignedByAnotherKeyIsRejectedBeforeTheInstaller"]),
]


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def run(m):
    path = os.path.join(ROOT, m["file"])
    original = open(path, encoding="utf-8").read()
    if original.count(m["old"]) != 1:
        return dict(id=m["id"], category=m["cat"], file=m["file"],
                    error="anchor not found exactly once (%d)" % original.count(m["old"]))
    try:
        open(path, "w", encoding="utf-8").write(original.replace(m["old"], m["new"]))
        cmd = [GRADLE, "--console=plain", ":app:testReleaseUnitTest"]
        for t in m["tests"]:
            cmd += ["--tests", t]
        proc = subprocess.run(cmd, cwd=ROOT, env=ENV, capture_output=True, text=True)
        out = proc.stdout + proc.stderr
        failed_tests = sorted({line.split(">")[1].strip() for line in out.splitlines()
                               if "FAILED" in line and ">" in line})
        result = dict(id=m["id"], category=m["cat"], file=m["file"],
                      gradle_exit=proc.returncode, failed_tests=failed_tests,
                      compile_error="e: file://" in out,
                      failure_lines=[l.strip() for l in out.splitlines() if "FAILED" in l][:6])
    finally:
        open(path, "w", encoding="utf-8").write(original)
    result["restored_byte_identical"] = sha(path) == BASE.get(m["file"])
    return result


if __name__ == "__main__":
    lo, hi = int(sys.argv[1]), int(sys.argv[2])
    results = []
    for m in MUTATIONS[lo:hi]:
        r = run(m)
        results.append(r)
        print(json.dumps(r, ensure_ascii=False), flush=True)
    with open("/tmp/mutation-results-%d-%d.json" % (lo, hi), "w") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
