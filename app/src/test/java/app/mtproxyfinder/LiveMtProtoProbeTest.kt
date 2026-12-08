package app.mtproxyfinder

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Optional smoke test against live public proxies:
 * ./gradlew testDebugUnitTest -PliveProbe=true --tests '*LiveMtProtoProbeTest'
 */
class LiveMtProtoProbeTest {

    @Test
    fun probesRealPublicProxies() = runBlocking {
        assumeTrue(
            "run with -PliveProbe=true to hit public proxies",
            System.getProperty("live.probe") == "true",
        )

        val fetch = ProxyRepository.fetchAll()
        val tcp = ProxyTester(samples = 2, timeoutMs = 2_000, concurrency = 40)
            .testAll(fetch.proxies)
            .toList()
            .mapNotNull { it.alive }
            .sortedBy { it.tcpMs ?: Int.MAX_VALUE }

        // Probe the fastest 120 reachable endpoints. The old bound of 80 was tuned
        // for a smaller feed set; with the mtpro.xyz replacements there are more
        // candidates, and probing a wider slice keeps the verified count
        // representative instead of dropping proxies to sampling noise.
        val sample = tcp.take(120)
        // verifyAll runs concurrently and measures each verified proxy twice, so
        // every result carries a median latency plus a stability count.
        val prober = MtProtoProber(timeoutMs = 7_000)
        val updates = prober.verifyAll(sample).toList()
        val verified = updates.mapNotNull { it.verified }
        val failures = updates.filter { it.verified == null }
        val ranked = ProxyRanking.ranked(verified)
        val best = ProxyRanking.best(verified)
        val latencies = verified.mapNotNull { it.latencyMs }.sorted()
        val now = System.currentTimeMillis()
        val staleVerified = verified.filter { ProxyFreshness.isStale(it, now) }
        // Exercise the real stale-cache coverage path against live proxies: drain a
        // queue of aged entries in bounded rounds until nothing is pending.
        val staleAge = now - ProxyFreshness.STALE_AFTER_MS - 60_000L
        val staleSeed = ranked.take(9).map { it.copy(measuredAt = staleAge) } + Proxy(
            server = "127.0.0.1",
            port = 1,
            secret = "7HQighJPBNMYVRNB6tdkVw",
            source = "live-stale-probe",
            latencyMs = 100,
            transport = "obfuscated2",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = staleAge,
        )
        val coverage = RevalidationQueue()
        coverage.enqueue(staleSeed)
        val rounds = mutableListOf<Int>()
        val refreshedFromQueue = mutableListOf<Proxy>()
        while (!coverage.isIdle()) {
            val batch = coverage.nextBatch()
            val refreshed = ProxyRevalidator.revalidate(batch)
            val removed = ProxyRevalidation.merge(staleSeed, batch, refreshed).removed.size
            coverage.complete(batch, refreshed, removed)
            refreshedFromQueue += refreshed
            rounds += batch.size
        }
        val revalidatedBest = ProxyRanking.best(refreshedFromQueue)

        val replacementSources = setOf("GitHub SoliSpirit", "t.me/MTPROTO_PROXY_FREE")
        val replacementParsed = replacementSources.sumOf { fetch.parsedBySource[it] ?: 0 }
        val replacementVerified = verified.count { it.source in replacementSources }
        val corroboratedParsed = fetch.proxies.count { it.sourceCount > 1 }
        val corroboratedVerified = verified.count { it.sourceCount > 1 }

        val report = buildString {
            appendLine("channels=${fetch.okSources}/${fetch.totalSources}")
            appendLine("parsed_proxies=${fetch.proxies.size}")
            appendLine("corroborated_parsed=$corroboratedParsed")
            appendLine(
                "source_parsed=" + fetch.parsedBySource.entries
                    .joinToString(" , ") { "${it.key}:${it.value}" },
            )
            appendLine(
                "source_verified=" + verified.groupingBy { it.source }.eachCount(),
            )
            appendLine("replacement_parsed=$replacementParsed")
            appendLine("replacement_verified=$replacementVerified")
            appendLine(
                "parsed_sample=" + fetch.proxies.take(5).joinToString(" , ") {
                    "${it.server}:${it.port} src=${it.source}"
                },
            )
            appendLine("source_errors=" + fetch.errors.joinToString("; "))
            appendLine("tcp_alive=${tcp.size} probed=${sample.size}")
            appendLine("mtproto_verified=${verified.size}")
            appendLine("corroborated_verified=$corroboratedVerified")
            appendLine("transports=" + verified.groupingBy { it.transport }.eachCount())
            appendLine(
                "latency_ms=" + latencies.let {
                    if (it.isEmpty()) "none" else "min=${it.first()} median=${prober.medianOf(it)}" +
                        " p90=${it[((it.size - 1) * 0.9).toInt()]} max=${it.last()}"
                },
            )
            appendLine(
                "stability=" + verified.count { it.probeOkSamples >= 2 } + "/" +
                    verified.size + " answered both handshakes",
            )
            appendLine(
                "freshness=fresh=${verified.size - staleVerified.size} stale=${staleVerified.size}" +
                    " window_minutes=${ProxyFreshness.STALE_AFTER_MS / 60_000}" +
                    " oldest_age_seconds=" +
                    (verified.maxOfOrNull { ProxyFreshness.ageMs(it, now) }?.div(1_000L) ?: 0L),
            )
            appendLine(
                "revalidation_queue=stale_discovered=${coverage.total}" +
                    " checked=${coverage.checked} dead_removed=${coverage.removed}" +
                    " pending=${coverage.pending} rounds=${rounds.size}" +
                    " fresh=${refreshedFromQueue.count { ProxyFreshness.isFresh(it, System.currentTimeMillis()) }}" +
                    " best=" + revalidatedBest?.let {
                        "${it.server}:${it.port} ${it.latencyMs}ms ${it.transport} " +
                            "${it.probeOkSamples}/${it.probeAttempts}"
                    },
            )
            appendLine(
                "best=" + best?.let {
                    "${it.server}:${it.port} ${it.latencyMs}ms ${it.transport} " +
                        "${it.probeOkSamples}/${it.probeAttempts} src=${it.source} srcs=${it.sourceCount}"
                },
            )
            appendLine(
                "top=" + ranked.take(5)
                    .joinToString(" , ") {
                        "${it.server}:${it.port} ${it.latencyMs}ms ${it.transport} ${it.probeOkSamples}/${it.probeAttempts}"
                    },
            )
            appendLine("verified_quality=")
            ranked.forEach {
                appendLine(
                    "  ${it.server}:${it.port} ${it.latencyMs}ms ${it.transport} " +
                        "ok=${it.probeOkSamples}/${it.probeAttempts} src=${it.source} srcs=${it.sourceCount}",
                )
            }
            appendLine(
                "failures=" + failures.groupingBy { it.error ?: "unknown" }.eachCount(),
            )
        }
        File("build/live-scan-report.txt").writeText(report)
        println(report)
        assertTrue("expected at least one verified MTProto proxy", verified.isNotEmpty())
        // Every configured feed must answer: a 403/401/hiccup is a real regression,
        // not something the report should quietly carry.
        assertTrue("source fetch errors remain: ${fetch.errors}", fetch.errors.isEmpty())
        assertTrue(
            "mtpro.xyz replacement feeds parsed no proxy: ${fetch.parsedBySource}",
            replacementSources.all { (fetch.parsedBySource[it] ?: 0) > 0 },
        )
        assertTrue(
            "mtpro.xyz replacement feeds produced no verified proxy: source_verified=" +
                "${verified.groupingBy { it.source }.eachCount()}",
            replacementVerified > 0,
        )
        // Quality, not just presence: every verified proxy must carry a measured
        // latency and a handshake count, and the suggestion must be the ranking head.
        val unmeasured = verified.filter {
            (it.latencyMs ?: 0) <= 0 || it.probeAttempts <= 0 || it.probeOkSamples <= 0
        }
        assertTrue("verified proxies without a quality metric: $unmeasured", unmeasured.isEmpty())
        assertTrue("no verified proxy to rank", best != null)
        assertEquals("best must be the first ranked proxy", ranked.first(), best)
        assertEquals(
            "best must be the lowest measured latency",
            verified.minOf { it.latencyMs ?: Int.MAX_VALUE },
            best?.latencyMs,
        )
        val rankedLatencies = ranked.mapNotNull { it.latencyMs }
        assertEquals("result list must be sorted by latency", rankedLatencies.sorted(), rankedLatencies)
        assertTrue(
            "at least one verified proxy should answer both handshakes",
            verified.any { it.probeOkSamples >= 2 },
        )
        assertTrue(
            "verified proxies without a fresh measurement timestamp: $staleVerified",
            staleVerified.isEmpty(),
        )
        assertEquals("coverage must discover every seeded stale entry", staleSeed.size, coverage.total)
        assertEquals("coverage must check every discovered entry", coverage.total, coverage.checked)
        assertEquals("coverage must not leave a pending backlog", 0, coverage.pending)
        assertTrue("coverage must run in bounded rounds", rounds.size >= 2)
        assertTrue("every round stays within the batch limit", rounds.all { it <= ProxyRevalidator.LIMIT })
        assertTrue("live revalidation of stale cache produced nothing", refreshedFromQueue.isNotEmpty())
        assertTrue(
            "the seeded dead cached entry must be removed by revalidation (removed=${coverage.removed})",
            coverage.removed >= 1,
        )
        assertTrue(
            "the dead entry must not come back as a revalidated proxy",
            refreshedFromQueue.none { it.server == "127.0.0.1" },
        )
        assertTrue(
            "revalidated proxies must carry a brand-new timestamp: " +
                refreshedFromQueue.map { it.measuredAt },
            refreshedFromQueue.all {
                it.measuredAt >= now && it.latencyMs != null && it.probeAttempts > 0
            },
        )
        assertEquals(
            "the suggestion after revalidation must be the ranking head of the fresh data",
            ProxyRanking.ranked(refreshedFromQueue).first(),
            revalidatedBest,
        )
    }
}
