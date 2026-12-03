package app.mtproxyfinder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

enum class ProxySourceFormat { TEXT, JSON }

/** One public channel/feed that publishes MTProto proxy links. */
data class ProxySource(
    val name: String,
    val url: String,
    val format: ProxySourceFormat,
)

/** Downloads public free-proxy lists and turns them into [Proxy] objects. */
object ProxyRepository {

    data class FetchResult(
        val proxies: List<Proxy>,
        val okSources: Int,
        val totalSources: Int,
        val errors: List<String> = emptyList(),
        /** Proxies each feed produced on its own, before cross-feed dedupe. */
        val parsedBySource: Map<String, Int> = emptyMap(),
    )

    // Public, always-free MTProto proxy feeds. Telegram channel preview pages expose
    // the same proxy links people share in the channel and need no account.
    //
    // mtpro.xyz/api was dropped: it now answers 403 (Cloudflare challenge) or 401
    // ("Forbidden") to every request that does not carry a paid API key, so it can
    // no longer contribute a single proxy. These two feeds replace it: SoliSpirit is
    // a hand-verified list refreshed daily, and the MTPROTO_PROXY_FREE channel is a
    // fresh public channel feed of the same kind the app already consumes.
    val SOURCES: List<ProxySource> = listOf(
        ProxySource(
            "GitHub SoliSpirit",
            "https://raw.githubusercontent.com/SoliSpirit/mtproto/master/all_proxies.txt",
            ProxySourceFormat.TEXT,
        ),
        ProxySource(
            "t.me/MTPROTO_PROXY_FREE",
            "https://t.me/s/MTPROTO_PROXY_FREE",
            ProxySourceFormat.TEXT,
        ),
        ProxySource(
            "GitHub ALIILAPRO",
            "https://raw.githubusercontent.com/ALIILAPRO/MTProtoProxy/main/mtproto.txt",
            ProxySourceFormat.TEXT,
        ),
        ProxySource("t.me/MTProtoProxies", "https://t.me/s/MTProtoProxies", ProxySourceFormat.TEXT),
        ProxySource("t.me/ProxyMTProto", "https://t.me/s/ProxyMTProto", ProxySourceFormat.TEXT),
        ProxySource("t.me/DirectProxy", "https://t.me/s/DirectProxy", ProxySourceFormat.TEXT),
        ProxySource("t.me/MTProto_Proxy", "https://t.me/s/MTProto_Proxy", ProxySourceFormat.TEXT),
        ProxySource("t.me/mtproto_proxy_free", "https://t.me/s/mtproto_proxy_free", ProxySourceFormat.TEXT),
        ProxySource("t.me/MTProxyT", "https://t.me/s/MTProxyT", ProxySourceFormat.TEXT),
    )

    /** Fetches and parses [sources]; tests inject local feeds instead of the internet. */
    suspend fun fetchAll(sources: List<ProxySource> = SOURCES): FetchResult = coroutineScope {
        val outcomes = sources
            .map { source -> async(Dispatchers.IO) { source to runCatching { fetch(source) } } }
            .awaitAll()

        val proxies = mutableListOf<Proxy>()
        val errors = mutableListOf<String>()
        val parsedBySource = LinkedHashMap<String, Int>()
        var okSources = 0

        for ((source, outcome) in outcomes) {
            outcome.onSuccess { list ->
                if (list.isNotEmpty()) okSources++
                parsedBySource[source.name] = list.size
                proxies += list
            }.onFailure { error ->
                parsedBySource[source.name] = 0
                errors += "${source.name}: ${error.message ?: error.javaClass.simpleName}"
            }
        }

        FetchResult(
            proxies = ProxyParser.dedupe(proxies),
            okSources = okSources,
            totalSources = sources.size,
            errors = errors,
            parsedBySource = parsedBySource,
        )
    }

    private fun fetch(source: ProxySource): List<Proxy> {
        val body = download(source.url)
        return when (source.format) {
            ProxySourceFormat.TEXT -> ProxyParser.parseText(body, source.name)
            ProxySourceFormat.JSON -> ProxyParser.parseJson(body, source.name)
        }
    }

    private fun download(url: String): String = with(URL(url).openConnection() as HttpURLConnection) {
        connectTimeout = 8_000
        readTimeout = 12_000
        requestMethod = "GET"
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", USER_AGENT)
        setRequestProperty("Accept", "*/*")
        try {
            if (responseCode !in 200..299) throw java.io.IOException("HTTP $responseCode")
            inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) break
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
        } finally {
            disconnect()
        }
    }

    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"
}
