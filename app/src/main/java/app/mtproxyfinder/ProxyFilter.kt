package app.mtproxyfinder

/** Which slice of the verified list the user is looking at. */
enum class ProxyFilterMode { ALL, FAKETLS, SECURE, CLASSIC, FAVORITES }

/**
 * Narrows the verified list without touching [ProxyRanking]: the remaining
 * entries keep their ranked order. Every whitespace-separated term of the query
 * must match the server, port, transport or feed names, so "tls 443" keeps the
 * FakeTLS proxies on port 443.
 */
object ProxyFilter {

    fun apply(
        proxies: List<Proxy>,
        query: String,
        mode: ProxyFilterMode,
        favorites: Set<String> = emptySet(),
    ): List<Proxy> = proxies.filter { matches(it, query, mode, favorites) }

    fun matches(
        proxy: Proxy,
        query: String,
        mode: ProxyFilterMode,
        favorites: Set<String> = emptySet(),
    ): Boolean {
        if (!matchesMode(proxy, mode, favorites)) return false
        return matchesQuery(proxy, query)
    }

    fun matchesMode(proxy: Proxy, mode: ProxyFilterMode, favorites: Set<String>): Boolean =
        when (mode) {
            ProxyFilterMode.ALL -> true
            ProxyFilterMode.FAKETLS -> proxy.transport == "fakeTLS"
            ProxyFilterMode.SECURE -> proxy.transport == "secure"
            ProxyFilterMode.CLASSIC -> proxy.transport == "obfuscated2"
            ProxyFilterMode.FAVORITES -> proxy.key in favorites
        }

    fun matchesQuery(proxy: Proxy, query: String): Boolean {
        val terms = query.trim().lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return true
        val haystack = buildString {
            append(proxy.server).append(' ')
            append(proxy.port).append(' ')
            append(proxy.transport ?: "").append(' ')
            append(transportWords(proxy.transport)).append(' ')
            append(proxy.sources.joinToString(" "))
        }.lowercase()
        return terms.all { it in haystack }
    }

    /** Friendly words a user may type for a transport, in English and Persian. */
    private fun transportWords(transport: String?): String = when (transport) {
        "fakeTLS" -> "tls faketls"
        "secure" -> "secure امن"
        "obfuscated2" -> "classic obfuscated2 کلاسیک"
        else -> ""
    }

    private val WHITESPACE = Regex("""\s+""")
}
