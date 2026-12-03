package app.mtproxyfinder

/**
 * Decides whether a measured proxy is still trustworthy.
 *
 * Public MTProto proxies die and get throttled constantly, so a measurement is
 * only valid for [STALE_AFTER_MS]. Cached entries without a timestamp (the old
 * cache format) count as stale: they were never measured by this version and must
 * be re-validated before they are offered as the first suggestion again.
 */
object ProxyFreshness {

    /** One hour: long enough to avoid re-probing on every launch, short enough to stay honest. */
    const val STALE_AFTER_MS = 60 * 60 * 1000L

    fun ageMs(proxy: Proxy, now: Long): Long =
        if (proxy.measuredAt <= 0L) Long.MAX_VALUE else (now - proxy.measuredAt).coerceAtLeast(0L)

    fun ageMinutes(proxy: Proxy, now: Long): Long =
        (ageMs(proxy, now) / 60_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toLong()

    /** Unknown timestamps are stale, as is anything at or beyond the threshold. */
    fun isStale(proxy: Proxy, now: Long): Boolean =
        proxy.measuredAt <= 0L || ageMs(proxy, now) >= STALE_AFTER_MS

    fun isFresh(proxy: Proxy, now: Long): Boolean = !isStale(proxy, now)
}
