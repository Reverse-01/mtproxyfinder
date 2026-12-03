package app.mtproxyfinder

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * Runs the updater's real GitHub client against api.github.com. Executed by the
 * `githubUpdateProbe` Gradle task, never by the unit-test suite: the offline suite
 * stays deterministic and gains no skipped tests.
 *
 * Arguments use `owner/repo@currentVersion` or `owner/repo@currentVersion:versionCode`;
 * a bare `owner/repo` uses 0.1, and an empty string probes the unconfigured-channel
 * path. Supplying the versionCode exercises the "must strictly increase" guard.
 */
fun main(args: Array<String>) {
    val targets = if (args.isEmpty()) listOf("@2.4") else args.toList()
    val lines = mutableListOf(
        "github_live_update_probe at=${Instant.now()}",
        "java=${System.getProperty("java.version")} os=${System.getProperty("os.name")}",
        // Proves which variant's compiled code answered: the release probe must
        // report type=release, the shipped versionCode/versionName and the channel.
        "build_config type=${BuildConfig.BUILD_TYPE} versionName=${BuildConfig.VERSION_NAME} " +
            "versionCode=${BuildConfig.VERSION_CODE} repo=${BuildConfig.UPDATE_REPO}",
    )

    for (target in targets) {
        val repo = if ('@' in target) target.substringBeforeLast('@') else target
        val installed = if ('@' in target) target.substringAfterLast('@') else "0.1"
        val version = installed.substringBefore(':').trim().ifBlank { "0.1" }
        val versionCode = installed.substringAfter(':', "").trim().toIntOrNull() ?: 0
        lines += ""
        lines += "probe_repo=${repo.ifBlank { "<unset>" }} installed=${version} installed_code=$versionCode"

        val result = runCatching { UpdateClient(repo, version).check() }
            .getOrElse { UpdateCheck.Failed("UNCAUGHT ${it.javaClass.simpleName}: ${it.message}") }
        when (result) {
            is UpdateCheck.Available -> {
                val update = result.update
                lines += "result=AVAILABLE version=${update.version}"
                lines += "release_url=${update.releaseUrl}"
                lines += "apk_name=${update.apkName}"
                lines += "apk_size=${update.sizeBytes}"
                lines += "apk_sha256=${update.sha256 ?: "<not published>"}"
                lines += "gate_model=post_download signer+versionCode from the APK"
                lines += "gate_signer_pinned=${ReleaseGate.PINNED_SIGNER_SHA256}"
                lines += "notes_first_line=${update.notes.lineSequence()
                    .firstOrNull { it.isNotBlank() }?.take(120).orEmpty()}"
                lines += "apk_url_host=${update.apkUrl?.let { runCatching { URL(it).host }.getOrNull() }.orEmpty()}"
                lines += "asset_probe=${probeAsset(update.apkUrl)}"
                lines += fullDownload(UpdateClient(repo, version), update)
            }

            UpdateCheck.UpToDate -> lines += "result=UP_TO_DATE"

            is UpdateCheck.Failed -> lines += "result=FAILED reason=${result.reason}"
        }
    }

    val report = lines.joinToString("\n") + "\n"
    print(report)
    File("build/live-update-report.txt").apply { parentFile?.mkdirs() }.writeText(report)
}

/**
 * Downloads the whole asset through the production client, which verifies the
 * declared size, the published SHA-256 and the ZIP signature before returning.
 */
private fun fullDownload(client: UpdateClient, update: AppUpdate): String {
    if (update.apkUrl == null) return "download=SKIPPED no_apk"
    val name = update.apkName.ifBlank { "update.apk" }
    val target = File("build/downloaded-assets/$name")
    return runCatching { client.download(update, target) }
        .map { file ->
            "download=OK path=${file.path} bytes=${file.length()} " +
                "sha256=${UpdateChecker.fileSha256(file)} " +
                "declared_digest=${update.sha256 ?: "<not published>"} " +
                "digest_verified=${update.sha256 != null}"
        }
        .getOrElse { error ->
            "download=FAILED error=${error.javaClass.simpleName}: ${error.message}"
        }
}

/** Reads the first four bytes of the asset to prove it is a real ZIP/APK download. */
private fun probeAsset(url: String?): String {
    if (url.isNullOrBlank()) return "no_asset"
    return runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MTProxyFinder-Android")
            setRequestProperty("Range", "bytes=0-3")
        }
        try {
            val code = connection.responseCode
            val bytes = connection.inputStream.use { it.readNBytes(4) }
            val magic = bytes.joinToString("") { byte -> "%02x".format(byte) }
            val zip = bytes.size == 4 &&
                bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()
            "HTTP $code magic=$magic looks_like_apk=$zip"
        } finally {
            connection.disconnect()
        }
    }.getOrElse { "error=${it.javaClass.simpleName}: ${it.message}" }
}
