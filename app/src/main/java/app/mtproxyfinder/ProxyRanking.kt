package app.mtproxyfinder

/**
 * Ranks verified proxies by measured quality instead of arrival order.
 *
 * Ordering (best first):
 *  1. MTProto handshake latency — median of the successful attempts; a proxy
 *     that was never measured (no latency) sorts last.
 *  2. Transport — FakeTLS is the most censorship-resistant, then secure
 *     (padded), then classic obfuscated2. This keeps ties on latency stable in a
 *     meaningful way instead of by alphabet.
 *  3. Stability — more successful handshakes out of the attempts win.
 *  4. Corroboration — an endpoint listed by more independent feeds wins, since
 *     repeated publication is evidence that it is not a one-off.
 *  5. Endpoint address — the final deterministic tie-break, so sorting the same
 *     list twice always yields exactly the same order.
 */
object ProxyRanking {

    private val TRANSPORT_ORDER = mapOf(
        "fakeTLS" to 0,
        "secure" to 1,
        "obfuscated2" to 2,
    )

    fun transportRank(proxy: Proxy): Int =
        TRANSPORT_ORDER[proxy.transport] ?: TRANSPORT_ORDER.size

    /** Compares by latency, then transport, then stability, then address. */
    fun compare(a: Proxy, b: Proxy): Int {
        val latencyA = a.latencyMs ?: Int.MAX_VALUE
        val latencyB = b.latencyMs ?: Int.MAX_VALUE
        if (latencyA != latencyB) return latencyA.compareTo(latencyB)

        val transportA = transportRank(a)
        val transportB = transportRank(b)
        if (transportA != transportB) return transportA.compareTo(transportB)

        if (a.probeOkSamples != b.probeOkSamples) {
            return b.probeOkSamples.compareTo(a.probeOkSamples)
        }
        if (a.probeAttempts != b.probeAttempts) {
            return a.probeAttempts.compareTo(b.probeAttempts)
        }

        if (a.sourceCount != b.sourceCount) {
            return b.sourceCount.compareTo(a.sourceCount)
        }

        return a.address.compareTo(b.address)
    }

    /** Sorted copy; `sortedWith` is stable, and [compare] is a total order. */
    fun ranked(proxies: List<Proxy>): List<Proxy> = proxies.sortedWith(::compare)

    /** The single proxy the app offers first, or null when nothing is verified. */
    fun best(proxies: List<Proxy>): Proxy? = proxies.minWithOrNull(::compare)
}
