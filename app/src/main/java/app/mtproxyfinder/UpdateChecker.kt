package app.mtproxyfinder

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A newer build published as a GitHub release. */
data class AppUpdate(
    val version: String,
    val releaseUrl: String,
    /** Null when the release exists but has no Android package attached. */
    val apkUrl: String?,
    val apkName: String,
    /** Size of the APK asset in bytes; 0 when GitHub did not report one. */
    val sizeBytes: Long,
    val notes: String,
    /** Lower-case hex SHA-256 the release declares for the APK, when it declares one. */
    val sha256: String? = null,
    /** versionCode the release declares for the APK, when it declares one. */
    val versionCode: Int? = null,
)

/** Outcome of one update check. */
sealed interface UpdateCheck {
    data class Available(val update: AppUpdate) : UpdateCheck
    data object UpToDate : UpdateCheck
    data class Failed(val reason: String) : UpdateCheck
}

/**
 * Reads the newest GitHub release and decides whether it is newer than the
 * installed build. Everything here is pure, so the comparison rules and the
 * release parsing are testable without a network or a device.
 */
object UpdateChecker {

    /** Hard ceiling for a downloaded update; a release APK is a few megabytes. */
    const val MAX_APK_BYTES: Long = 80L * 1024 * 1024

    /**
     * True when [candidate] is a later version than [current]. Segments are
     * compared numerically, so 2.10 beats 2.9 (a plain string compare would say
     * the opposite), and a pre-release such as "2.4-beta" never outranks the
     * final "2.4".
     */
    fun isNewer(candidate: String, current: String): Boolean {
        val candidateParts = numericParts(candidate)
        if (candidateParts.isEmpty()) return false
        val currentParts = numericParts(current)
        for (index in 0 until maxOf(candidateParts.size, currentParts.size)) {
            val left = candidateParts.getOrElse(index) { "0" }
            val right = currentParts.getOrElse(index) { "0" }
            val comparison = compareNumeric(left, right)
            if (comparison != 0) return comparison > 0
        }
        // Same numbers: only a final release outranks a pre-release of itself.
        return preRelease(candidate) == null && preRelease(current) != null
    }

    /**
     * Parses `releases/latest`; [UpdateCheck.Available] only for a real update.
     *
     * This only parses the answer. Whether the release may actually be installed is
     * decided by [ReleaseGate] from the published bytes' digest, size and signer,
     * never from the editable release notes.
     */
    fun parseRelease(body: String, currentVersion: String): UpdateCheck {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return UpdateCheck.Failed("پاسخ GitHub قابل خواندن نبود")
        val tag = root.optString("tag_name", "").trim()
        if (tag.isBlank()) return UpdateCheck.Failed("این ریلیز برچسب نسخه ندارد")
        if (!isNewer(tag, currentVersion)) return UpdateCheck.UpToDate

        val version = tag.removePrefix("v").removePrefix("V").trim()
        val asset = apkAsset(version, root.optJSONArray("assets"))
        return UpdateCheck.Available(
            AppUpdate(
                version = version,
                releaseUrl = root.optString("html_url", "").trim(),
                apkUrl = asset?.url,
                apkName = asset?.name.orEmpty(),
                sizeBytes = asset?.size ?: 0L,
                notes = root.optString("body", "").trim(),
                sha256 = asset?.digest,
            ),
        )
    }

    /**
     * Reads GitHub's asset `digest` field ("sha256:<hex>"). Releases published
     * before digests existed carry no value, and a digest for another algorithm is
     * not something this updater can check, so both yield null instead of a guess.
     */
    fun sha256Digest(digest: String): String? {
        val value = digest.trim()
        if (!value.startsWith("sha256:", ignoreCase = true)) return null
        val hex = value.substringAfter(':').trim().lowercase()
        val isHex = hex.all { it in '0'..'9' || it in 'a'..'f' }
        return hex.takeIf { it.length == 64 && isHex }
    }

    /** Streams [file] through SHA-256 and returns lower-case hex. */
    fun fileSha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * File name a downloaded package is stored under. The version string comes from
     * the release tag, which a repository owner controls, so it is stripped down to
     * `[A-Za-z0-9._-]`, cannot start with a dot and is length-capped: a tag such as
     * `../../files/evil` must never address anything outside the cache directory.
     */
    fun downloadFileName(version: String): String {
        val safe = version
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trimStart('.')
            .take(64)
            .ifBlank { "update" }
        return "mtproxyfinder-$safe.apk"
    }

    /**
     * True when [url] is an absolute URL this updater may download from: HTTPS, or
     * plain HTTP only for a loopback host. A loopback connection never leaves the
     * device (it is how local test servers and `adb reverse` are addressed), so it
     * is not a network downgrade; a remote host over plain HTTP is always refused.
     */
    fun isSecureAssetUrl(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        val parsed = runCatching { java.net.URL(value) }.getOrNull() ?: return false
        val host = parsed.host.orEmpty().trim('[', ']')
        if (host.isEmpty()) return false
        return when (parsed.protocol.lowercase()) {
            "https" -> true
            "http" -> host.equals("localhost", ignoreCase = true) ||
                host == "127.0.0.1" || host == "::1"

            else -> false
        }
    }

    /** True when [file] starts with a ZIP signature, as every APK does. */
    fun looksLikeApk(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        val header = ByteArray(4)
        val read = runCatching { FileInputStream(file).use { it.read(header) } }.getOrDefault(0)
        if (read < 4) return false
        return header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            (
                (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                    (header[2] == 0x05.toByte() && header[3] == 0x06.toByte())
                )
    }

    /**
     * Digits of each segment with leading zeros dropped. Kept as strings because a
     * tag such as "2.99999999999" does not fit an Int, and dropping that segment
     * would silently make a newer release look older.
     */
    private fun numericParts(version: String): List<String> = version.trim()
        .removePrefix("v")
        .removePrefix("V")
        .substringBefore('-')
        .substringBefore('+')
        .split('.')
        .mapNotNull { part ->
            val digits = part.takeWhile(Char::isDigit)
            if (digits.isEmpty()) null else digits.trimStart('0').ifEmpty { "0" }
        }

    /** Digit strings without leading zeros compare correctly by length, then text. */
    private fun compareNumeric(left: String, right: String): Int =
        if (left.length != right.length) left.length.compareTo(right.length) else left.compareTo(right)

    private fun preRelease(version: String): String? {
        val trimmed = version.trim().removePrefix("v").removePrefix("V")
        val index = trimmed.indexOfFirst { it == '-' || it == '+' }
        if (index < 0) return null
        return trimmed.substring(index + 1).ifBlank { null }
    }

    private data class Asset(
        val name: String,
        val url: String,
        val size: Long,
        val digest: String?,
    )

    /**
     * Picks the release APK. A release can carry other artifacts, so the name the app
     * itself publishes (`mtproxyfinder-<version>.apk`) wins, then any APK whose name
     * mentions the app.
     *
     * When nothing identifies the app, only a lone APK is accepted: with several
     * unrelated packages there is no way to tell which one is meant, and downloading
     * a guess ends in a rejected install instead of the right package.
     */
    private fun apkAsset(version: String, assets: JSONArray?): Asset? {
        if (assets == null) return null
        val candidates = buildList {
            for (index in 0 until assets.length()) {
                val item = assets.optJSONObject(index) ?: continue
                val name = item.optString("name", "")
                val url = item.optString("browser_download_url", "").trim()
                if (url.isEmpty() || !name.endsWith(".apk", ignoreCase = true)) continue
                // A plain-HTTP or malformed asset link is not a download candidate:
                // there is no insecure fallback and no guessing at another asset.
                if (!isSecureAssetUrl(url)) continue
                add(
                    Asset(
                        name = name,
                        url = url,
                        size = item.optLong("size", 0L),
                        digest = sha256Digest(item.optString("digest", "")),
                    ),
                )
            }
        }
        return candidates.firstOrNull { it.name.equals(downloadFileName(version), ignoreCase = true) }
            ?: candidates.firstOrNull { it.name.contains("mtproxy", ignoreCase = true) }
            ?: candidates.singleOrNull()
    }
}

/**
 * Talks to the GitHub releases API. Kept apart from [UpdateChecker] so parsing
 * rules stay testable without sockets and this layer stays free of Android APIs.
 */
class UpdateClient(
    private val repo: String,
    private val currentVersion: String,
    private val apiBase: String = DEFAULT_API,
    // Timeouts are injectable so the failure paths can be tested without waiting
    // for the production values; the defaults are what ships.
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    // A short pause between attempts; tests set it to 0 so the retry path is not a sleep.
    private val retryDelayMs: Long = RETRY_DELAY_MS,
) {

    fun check(): UpdateCheck {
        if (!REPO_PATTERN.matches(repo)) {
            return UpdateCheck.Failed("کانال بروزرسانی تنظیم نشده است")
        }
        return try {
            val body = request("$apiBase/repos/$repo/releases/latest", "application/vnd.github+json")
            UpdateChecker.parseRelease(body, currentVersion)
        } catch (e: HttpStatusException) {
            if (e.code == 404) missingReleaseMessage() else UpdateCheck.Failed(e.friendlyMessage)
        } catch (e: IOException) {
            UpdateCheck.Failed("اتصال به GitHub برقرار نشد")
        }
    }

    /**
     * GitHub answers 404 both for a repository that does not exist and for one that
     * simply has no published release yet, and the body is the same "Not Found".
     * One extra lookup turns that into an actionable message instead of claiming a
     * release is missing on a repository that was never there.
     */
    private fun missingReleaseMessage(): UpdateCheck = try {
        request("$apiBase/repos/$repo", "application/vnd.github+json")
        UpdateCheck.Failed("مخزن $repo هست ولی هنوز ریلیزی منتشر نشده است")
    } catch (e: HttpStatusException) {
        when (e.code) {
            404 -> UpdateCheck.Failed("مخزن بروزرسانی ($repo) پیدا نشد")
            403, 429 -> UpdateCheck.Failed(RATE_LIMIT_MESSAGE)
            else -> UpdateCheck.Failed(e.friendlyMessage)
        }
    } catch (e: IOException) {
        // The release lookup answered 404, but the confirming lookup never
        // completed. Claiming "no release" here would hide a network problem.
        UpdateCheck.Failed("اتصال به GitHub برقرار نشد")
    }

    /** Streams [update]'s APK into [target] and verifies it before returning. */
    fun download(
        update: AppUpdate,
        target: File,
        onProgress: (Int) -> Unit = {},
    ): File {
        val url = update.apkUrl ?: throw IOException("این ریلیز فایل APK ندارد")
        // The asset URL is the only thing fetched here, so it must be HTTPS and a
        // real absolute URL. A plain-HTTP link (downgrade) is refused outright;
        // there is no insecure fallback.
        if (!UpdateChecker.isSecureAssetUrl(url)) {
            throw IOException(INSECURE_LINK)
        }
        if (update.sizeBytes > UpdateChecker.MAX_APK_BYTES) {
            throw IOException(TOO_LARGE)
        }

        target.parentFile?.mkdirs()
        var lastError: Throwable? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                return transfer(update, url, target, onProgress)
            } catch (e: Throwable) {
                lastError = e
                // Only a hiccup is retried: a 5xx from the asset host, or a read that
                // timed out after the connection was up. A digest mismatch, a short
                // body, an insecure redirect or a 4xx is a decision, never a retry.
                if (attempt == MAX_ATTEMPTS || !isRetryable(e)) throw friendly(e)
                if (retryDelayMs > 0) runCatching { Thread.sleep(retryDelayMs) }
            }
        }
        throw lastError ?: IOException("دریافت بسته ناموفق بود")
    }

    /**
     * One attempt: resumes a partial `.part` file when the host allows it, streams
     * the rest, then verifies size, ZIP signature and the published digest before
     * the rename that makes the package visible to the installer.
     *
     * A partial file survives a failed attempt on purpose: a mobile connection that
     * drops after 4 of 5 MB must continue from 4 MB, not start over. Every resumed
     * byte is still covered by the size and digest checks at the end, so a stale or
     * foreign `.part` fails closed instead of being installed.
     */
    private fun transfer(
        update: AppUpdate,
        url: String,
        target: File,
        onProgress: (Int) -> Unit,
    ): File {
        val part = File(target.path + ".part")
        val expectedTotal = update.sizeBytes.takeIf { it > 0 }
        var resumeFrom = if (part.isFile) part.length() else 0L
        // Without a published size there is nothing to validate a resume against,
        // and a part that is not smaller than the package cannot be continued.
        if (expectedTotal == null || resumeFrom >= expectedTotal) resumeFrom = 0L

        // A 416 means the stored part is not a usable prefix (for example it is
        // longer than the release, or came from a different package): start over.
        var connection = try {
            openAsset(url, resumeFrom)
        } catch (e: AssetStatusException) {
            if (resumeFrom > 0 && e.code == HTTP_RANGE_NOT_SATISFIABLE) {
                part.delete()
                resumeFrom = 0L
                openAsset(url)
            } else {
                throw e
            }
        }
        if (resumeFrom > 0) {
            connection = when (connection.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = parseContentRange(connection.getHeaderField("Content-Range"))
                    val continuesSamePackage = range != null &&
                        range.start == resumeFrom &&
                        (range.total == null || range.total == expectedTotal)
                    if (continuesSamePackage) {
                        connection
                    } else {
                        // A 206 for another range or another total is not ours to append.
                        connection.disconnect()
                        part.delete()
                        resumeFrom = 0L
                        openAsset(url)
                    }
                }

                else -> {
                    // 200 means the host ignored Range: the body starts at byte 0.
                    resumeFrom = 0L
                    connection
                }
            }
        }

        val append = resumeFrom > 0L
        try {
            val declared = connection.contentLengthLong.takeIf { it > 0 } ?: 0L
            val total = expectedTotal
                ?: (resumeFrom + declared).takeIf { it > 0 }
                ?: 0L
            if (total > UpdateChecker.MAX_APK_BYTES) {
                throw IOException(TOO_LARGE)
            }
            connection.inputStream.use { input ->
                java.io.FileOutputStream(part, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var written = resumeFrom
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > UpdateChecker.MAX_APK_BYTES) {
                            throw IOException(TOO_LARGE)
                        }
                        output.write(buffer, 0, read)
                        if (total > 0) {
                            val percent = ((written * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            connection.disconnect()
            // The partial file is deliberately kept so the next attempt (or the next
            // launch) can continue it; a definitive verdict below deletes it.
            // Every transport failure becomes a message the card can show; a raw
            // "Read timed out" or "Connection refused" is not user-facing.
            throw when (e) {
                is java.net.SocketTimeoutException -> IOException(TIMEOUT_MESSAGE, e)
                is java.net.UnknownHostException -> IOException("اتصال به GitHub برقرار نشد", e)
                is javax.net.ssl.SSLException ->
                    IOException("اتصال امن به GitHub برقرار نشد", e)
                else -> e
            }
        }
        connection.disconnect()

        if (expectedTotal != null && part.length() != expectedTotal) {
            part.delete()
            throw IOException("فایل دریافتی کامل نیست")
        }
        if (!UpdateChecker.looksLikeApk(part)) {
            part.delete()
            throw IOException("فایل دریافتی یک بستهٔ اندروید معتبر نیست")
        }
        // When the release publishes a digest, the bytes on disk must match it:
        // a truncated, swapped or wrongly resumed package is never handed over.
        val expected = update.sha256
        if (expected != null && UpdateChecker.fileSha256(part) != expected) {
            part.delete()
            throw IOException("چک‌سام فایل دریافتی با ریلیز هم‌خوان نیست")
        }
        if (target.exists() && !target.delete()) {
            part.delete()
            throw IOException("جایگزینی بستهٔ قبلی ناموفق بود")
        }
        if (!part.renameTo(target)) {
            part.delete()
            throw IOException("ذخیرهٔ بسته ناموفق بود")
        }
        return target
    }

    /**
     * Parses `bytes 1024-2047/4096`. Returns null for anything else, so an
     * unreadable Content-Range is treated as "cannot resume", never as "resume".
     */
    private fun parseContentRange(value: String?): ContentRange? {
        val text = value?.trim().orEmpty()
        if (!text.startsWith("bytes ", ignoreCase = true)) return null
        val spec = text.substring(5).trim()
        val range = spec.substringBefore('/').trim()
        val start = range.substringBefore('-').trim().toLongOrNull() ?: return null
        val totalText = spec.substringAfter('/', "").trim()
        return ContentRange(start, totalText.toLongOrNull())
    }

    private data class ContentRange(val start: Long, val total: Long?)

    /**
     * Opens the asset, asking from [rangeFrom] when a partial download is being
     * continued, following at most [MAX_REDIRECTS] hops and validating each
     * destination with [UpdateChecker.isSecureAssetUrl] before a connection is made.
     * GitHub answers an asset request with a 302 to its object host, so redirects are
     * required; following them blindly is what would let a downgrade through.
     */
    private fun openAsset(url: String, rangeFrom: Long = 0L): HttpURLConnection {
        var current = url
        var hops = 0
        while (true) {
            if (!UpdateChecker.isSecureAssetUrl(current)) throw IOException(INSECURE_LINK)
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                // Redirects are resolved here, one hop at a time, so every
                // destination is checked before it is contacted.
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/octet-stream")
                if (rangeFrom > 0) setRequestProperty("Range", "bytes=$rangeFrom-")
            }
            val code = try {
                connection.responseCode
            } catch (e: Throwable) {
                connection.disconnect()
                throw e
            }
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("پاسخ تغییرمسیر GitHub نشانی مقصد نداشت")
                }
                hops += 1
                if (hops > MAX_REDIRECTS) {
                    throw IOException("تغییرمسیرهای پی‌درپی بیش از حد مجاز است")
                }
                current = runCatching { URL(URL(current), location.trim()).toString() }
                    .getOrElse { throw IOException("نشانی مقصد تغییرمسیر معتبر نیست") }
                continue
            }
            if (code !in 200..299) {
                connection.disconnect()
                throw AssetStatusException(code, httpFailure(code).message.orEmpty())
            }
            return connection
        }
    }

    /**
     * The user-facing form of a transport failure. [openAsset] fails before the
     * transfer loop is entered, so its raw socket errors are normalised here; a
     * failure the transfer already translated passes through unchanged.
     */
    private fun friendly(error: Throwable): IOException = when (error) {
        is java.net.SocketTimeoutException -> IOException(TIMEOUT_MESSAGE, error)
        is java.net.UnknownHostException -> IOException("اتصال به GitHub برقرار نشد", error)
        is javax.net.ssl.SSLException -> IOException("اتصال امن به GitHub برقرار نشد", error)
        is IOException -> error
        else -> IOException("دریافت بسته ناموفق بود", error)
    }

    /** True for a failure a second request can plausibly fix. */
    private fun isRetryable(error: Throwable): Boolean = when (error) {
        is AssetStatusException -> error.code in 500..599
        is java.net.SocketTimeoutException -> true
        else -> false
    }

    private fun request(url: String, accept: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", accept)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw HttpStatusException(code)
            return connection.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_RESPONSE_BYTES) {
                        throw IOException("پاسخ GitHub بیش از حد بزرگ است")
                    }
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * A failed asset request in the same plain language as the check path, so a
     * 403/429/404/5xx never reaches the UI as "HTTP 500".
     */
    private fun httpFailure(code: Int): IOException = when (code) {
        403, 429 -> IOException(RATE_LIMIT_MESSAGE)
        404 -> IOException("فایل بستهٔ بروزرسانی در این ریلیز پیدا نشد")
        in 500..599 -> IOException("GitHub پاسخ $code داد؛ کمی بعد دوباره تلاش کن")
        else -> IOException("دریافت بسته ناموفق بود (HTTP $code)")
    }

    /**
     * A non-2xx answer for the asset itself. The code is kept (the card is shown the
     * friendly message) so a 5xx can be retried while a 4xx is final.
     */
    private class AssetStatusException(val code: Int, message: String) : IOException(message)

    private class HttpStatusException(val code: Int) : IOException("HTTP $code") {
        val friendlyMessage: String
            get() = when (code) {
                404 -> "ریلیزی برای این مخزن پیدا نشد"
                403, 429 -> RATE_LIMIT_MESSAGE
                else -> "GitHub پاسخ $code داد"
            }
    }

    private companion object {
        const val DEFAULT_API = "https://api.github.com"
        const val CONNECT_TIMEOUT_MS = 12_000
        const val READ_TIMEOUT_MS = 20_000
        const val MAX_RESPONSE_BYTES = 512 * 1024
        const val USER_AGENT = "MTProxyFinder-Android"
        const val MAX_ATTEMPTS = 3
        const val MAX_REDIRECTS = 5
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val RETRY_DELAY_MS = 400L
        const val INSECURE_LINK = "لینک بستهٔ بروزرسانی امن نیست؛ فقط HTTPS پذیرفته می‌شود"
        const val TOO_LARGE = "حجم بستهٔ بروزرسانی بیش از حد مجاز است"
        const val TIMEOUT_MESSAGE = "زمان دریافت بسته به پایان رسید؛ اتصال کند یا ناپایدار است"
        const val RATE_LIMIT_MESSAGE =
            "سهمیهٔ بررسی بروزرسانی تمام شد؛ کمی بعد دوباره تلاش کن"
        val REPO_PATTERN = Regex("""^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$""")
    }
}
