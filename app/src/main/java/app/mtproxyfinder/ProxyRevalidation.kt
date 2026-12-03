package app.mtproxyfinder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Merges the result of re-measuring stale cached proxies back into the list.
 *
 * A proxy that answered again replaces its cached entry (new latency, stability
 * and timestamp) and a proxy that failed is removed, so it can never stay the
 * first suggestion. Proxies that were not part of the revalidation batch are
 * untouched. The merged list is re-ranked with [ProxyRanking].
 */
object ProxyRevalidation {

    data class Merge(
        val proxies: List<Proxy>,
        val removed: List<Proxy>,
        val changed: Boolean,
    )

    fun merge(current: List<Proxy>, candidates: List<Proxy>, refreshed: List<Proxy>): Merge {
        if (candidates.isEmpty()) return Merge(current, emptyList(), false)

        val candidateKeys = candidates.mapTo(HashSet()) { it.key }
        val refreshedByKey = refreshed.associateBy { it.key }
        val removed = mutableListOf<Proxy>()

        val merged = current.mapNotNull { proxy ->
            when {
                proxy.key !in candidateKeys -> proxy
                refreshedByKey.containsKey(proxy.key) -> refreshedByKey.getValue(proxy.key)
                else -> {
                    removed += proxy
                    null
                }
            }
        }

        return Merge(
            proxies = ProxyRanking.ranked(merged),
            removed = removed,
            changed = removed.isNotEmpty() || refreshed.isNotEmpty(),
        )
    }
}

/**
 * Re-probes stale cached proxies with a small, bounded batch so coming up from a
 * stale cache never blocks or slows the normal scan.
 */
object ProxyRevalidator {

    /** Cached proxies re-measured per round; rounds continue until the queue is empty. */
    const val LIMIT = 6
    private const val CONCURRENCY = 4
    private const val TIMEOUT_MS = 5_000

    suspend fun revalidate(
        proxies: List<Proxy>,
        prober: MtProtoProber = MtProtoProber(timeoutMs = TIMEOUT_MS, concurrency = CONCURRENCY),
        now: () -> Long = System::currentTimeMillis,
    ): List<Proxy> = coroutineScope {
        proxies
            .take(LIMIT)
            .map { proxy ->
                async(Dispatchers.IO) {
                    val result = prober.measure(proxy)
                    if (!result.ok) {
                        null
                    } else {
                        proxy.copy(
                            latencyMs = result.latencyMs,
                            transport = result.transport,
                            probeOkSamples = result.okSamples,
                            probeAttempts = result.attempts,
                            measuredAt = now(),
                        )
                    }
                }
            }
            .awaitAll()
            .filterNotNull()
    }
}

/**
 * A queue of stale proxies that are re-measured in bounded rounds until nothing
 * is left. Every stale key is attempted at most once per stale cycle: once a
 * proxy answers it gets a fresh timestamp and is only queued again after it ages
 * out again. A proxy that keeps failing is removed from the result list, so it is
 * never re-queued.
 */
class RevalidationQueue(private val batchSize: Int = ProxyRevalidator.LIMIT) {

    private val queued = LinkedHashMap<String, Proxy>()
    private val attempted = HashSet<String>()

    /** Stale proxies discovered so far in this coverage cycle. */
    var total = 0
        private set

    /** Proxies already re-measured in this coverage cycle. */
    var checked = 0
        private set

    /** Proxies dropped because revalidation rejected them. */
    var removed = 0
        private set

    val pending: Int get() = queued.size

    fun enqueue(stale: List<Proxy>): Int {
        var added = 0
        for (proxy in stale) {
            if (proxy.key in attempted || queued.containsKey(proxy.key)) continue
            queued[proxy.key] = proxy
            added++
        }
        total += added
        return added
    }

    fun nextBatch(): List<Proxy> {
        val batch = queued.values.take(batchSize)
        for (proxy in batch) {
            queued.remove(proxy.key)
            attempted += proxy.key
        }
        return batch
    }

    fun complete(batch: List<Proxy>, refreshed: List<Proxy>, removedCount: Int) {
        checked += batch.size
        removed += removedCount
        // A proxy that answered is fresh now; a later age-out cycle may check it
        // again. Dead ones are already gone from the list and stay attempted.
        for (proxy in refreshed) attempted.remove(proxy.key)
    }

    fun isIdle(): Boolean = queued.isEmpty()

    fun reset() {
        queued.clear()
        attempted.clear()
        total = 0
        checked = 0
        removed = 0
    }
}
