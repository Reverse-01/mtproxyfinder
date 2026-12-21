package app.mtproxyfinder

import org.json.JSONArray
import org.json.JSONObject

/** Turns raw source payloads (HTML, plain text, JSON) into valid proxy entries. */
object ProxyParser {

    private val linkRegex = Regex(
        """(?:tg://proxy|https?://t\.me/proxy)\?([^\s"'<>\\]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val hostRegex = Regex("""^[a-z0-9]([a-z0-9\-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9\-]*[a-z0-9])?)+$""")

    private val secretRegex = Regex("""^[A-Za-z0-9_\-+/=]{22,200}$""")

    private val rawLineRegex = Regex("""^([^\s:]+):(\d{1,5}):(\S+)$""")

    /** Extracts every proxy link found in HTML or plain text. */
    fun parseText(text: String, source: String): List<Proxy> {
        val cleaned = text.replace("&amp;", "&").replace("&#38;", "&")
        return linkRegex.findAll(cleaned)
            .mapNotNull { match -> parseQuery(match.groupValues[1], source) }
            .toList()
    }

    /**
     * Parses a single proxy the way a user pastes it: a Telegram link
     * (`tg://proxy?...` or `https://t.me/proxy?...`) or a plain
     * `server:port:secret` line. Returns null when nothing valid is found.
     */
    fun parseSingle(input: String, source: String): Proxy? {
        parseText(input, source).firstOrNull()?.let { return it }
        val match = rawLineRegex.matchEntire(input.trim()) ?: return null
        val (server, port, secret) = match.destructured
        return build(server, port.toIntOrNull(), secret, source)
    }

    /** Extracts proxies from the JSON shape used by public proxy APIs. */
    fun parseJson(text: String, source: String): List<Proxy> {
        val trimmed = text.trim()
        return try {
            when {
                trimmed.startsWith("[") -> parseArray(JSONArray(trimmed), source)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    val array = root.optJSONArray("proxies")
                        ?: root.optJSONArray("data")
                        ?: root.optJSONArray("result")
                    array?.let { parseArray(it, source) }.orEmpty()
                }
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Removes duplicate endpoints while keeping the first occurrence, and merges
     * the feeds that published each one into [Proxy.sources]. Dropping the repeated
     * entries is still correct, but their corroboration is evidence: an endpoint
     * listed by several independent feeds is less likely to be a one-off.
     */
    fun dedupe(proxies: List<Proxy>): List<Proxy> {
        val byKey = LinkedHashMap<String, Proxy>()
        for (proxy in proxies) {
            val existing = byKey[proxy.key]
            byKey[proxy.key] = if (existing == null) {
                proxy
            } else {
                existing.copy(sources = (existing.sources + proxy.sources).distinct())
            }
        }
        return byKey.values.toList()
    }

    private fun parseArray(array: JSONArray, source: String): List<Proxy> {
        val result = ArrayList<Proxy>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val server = firstNonBlank(item, "host", "server", "ip", "address")
            val port = when (val raw = firstNonBlank(item, "port", "proxy_port")) {
                null -> null
                else -> raw.toIntOrNull()
            }
            val secret = firstNonBlank(item, "secret", "proxy_secret")
            build(server, port, secret, source)?.let(result::add)
        }
        return result
    }

    private fun firstNonBlank(json: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = json.optString(key, "").trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun parseQuery(query: String, source: String): Proxy? {
        val params = HashMap<String, String>()
        for (part in query.split('&')) {
            val index = part.indexOf('=')
            if (index > 0) {
                params[part.substring(0, index).trim().lowercase()] = part.substring(index + 1).trim()
            }
        }
        return build(
            server = params["server"],
            port = params["port"]?.toIntOrNull(),
            secret = params["secret"],
            source = source,
        )
    }

    /** Validates and normalizes a single proxy entry. */
    fun build(server: String?, port: Int?, secret: String?, source: String): Proxy? {
        if (server.isNullOrBlank() || secret.isNullOrBlank() || port == null) return null
        val host = server.trim().trimEnd('.').lowercase()
        if (!hostRegex.matches(host)) return null
        if (port !in 1..65535) return null
        if (!secretRegex.matches(secret.trim())) return null
        // Reject secrets Telegram itself would refuse (bad length / prefix).
        if (SecretParser.parse(secret.trim()) == null) return null
        return Proxy(server = host, port = port, secret = secret.trim(), source = source)
    }
}
