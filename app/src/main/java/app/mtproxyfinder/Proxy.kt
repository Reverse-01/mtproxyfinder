package app.mtproxyfinder

/**
 * A single MTProto proxy endpoint.
 *
 * [secret] is Telegram's proxy secret: either 32+ hex characters or a base64url key,
 * optionally prefixed with "dd"/"ee" for fake-TLS proxies.
 */
data class Proxy(
    val server: String,
    val port: Int,
    val secret: String,
    val source: String,
    /** Every feed that published this endpoint; [source] is the first one. */
    val sources: List<String> = listOf(source),
    val latencyMs: Int? = null,
    val tcpMs: Int? = null,
    /** Successful TCP connects out of [tcpSamples] attempts. */
    val okSamples: Int = 0,
    val tcpSamples: Int = 0,
    val transport: String? = null,
    /** Successful MTProto handshakes out of [probeAttempts]; 0 means unmeasured. */
    val probeOkSamples: Int = 0,
    val probeAttempts: Int = 0,
    /** Wall-clock time of the last successful MTProto measurement; 0 = unknown. */
    val measuredAt: Long = 0L,
) {
    /** True when at least one real MTProto handshake was measured on this proxy. */
    val measured: Boolean get() = probeAttempts > 0 && probeOkSamples > 0

    /** How many independent feeds listed this endpoint; 1 means single-source. */
    val sourceCount: Int get() = sources.distinct().size

    val key: String get() = "$server:$port:$secret"

    /** Deep link understood by the official Telegram clients. */
    val tgLink: String get() = "tg://proxy?server=$server&port=$port&secret=$secret"

    /** Web fallback that opens Telegram's proxy page or the browser. */
    val webLink: String get() = "https://t.me/proxy?server=$server&port=$port&secret=$secret"

    val address: String get() = "$server:$port"
}
