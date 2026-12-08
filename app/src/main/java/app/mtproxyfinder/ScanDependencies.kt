package app.mtproxyfinder

import kotlinx.coroutines.flow.Flow

/**
 * Seam between the scan pipeline and its network implementation. Production
 * always uses the defaults; UI tests replace them with deterministic fakes so
 * screens can be rendered offline.
 */
data class ScanDependencies(
    val fetch: suspend () -> ProxyRepository.FetchResult = { ProxyRepository.fetchAll() },
    val testProxies: (List<Proxy>) -> Flow<ProxyTester.Update> = { ProxyTester().testAll(it) },
    val verifyProxies: (List<Proxy>) -> Flow<MtProtoProber.Update> = { MtProtoProber().verifyAll(it) },
    /** Re-measures stale cached proxies; returns only the ones that still work. */
    val revalidate: suspend (List<Proxy>) -> List<Proxy> = { ProxyRevalidator.revalidate(it) },
    /** Injectable clock so freshness can be tested without waiting an hour. */
    val now: () -> Long = System::currentTimeMillis,
)

object AppDependencies {
    @Volatile
    var scan: ScanDependencies = ScanDependencies()

    /** Overridable so UI tests never touch GitHub. */
    @Volatile
    var update: UpdateDependencies = UpdateDependencies()
}
