package app.mtproxyfinder

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Owns the scan pipeline so rotation does not restart a scan, lose progress or
 * reconnect Telegram. Results survive as long as the Activity is recreated; the
 * last verified list is also cached on disk by [ProxyCache].
 */
class ScanViewModel(
    // The application context, never an Activity: a ViewModel outlives its
    // Activity, so anything narrower here would be a leak.
    private val application: Application,
    private val deps: ScanDependencies = AppDependencies.scan,
    private val freshnessTickMs: Long = DEFAULT_FRESHNESS_TICK_MS,
) : ViewModel() {

    enum class Phase { STARTING, REFRESHING, TESTING, PROBING, DONE, NO_ALIVE, NO_VERIFIED, FAILED, CANCELLED }

    data class UiState(
        val phase: Phase = Phase.STARTING,
        val verified: List<Proxy> = emptyList(),
        val tested: Int = 0,
        val tcpTotal: Int = 0,
        val alive: Int = 0,
        val probed: Int = 0,
        val probeTotal: Int = 0,
        val scanned: Int = 0,
        val okSources: Int = 0,
        val totalSources: Int = 0,
        val cachedAt: Long = 0L,
        val connect: Proxy? = null,
        val revalidation: RevalidationProgress? = null,
        /** Progress and outcome of the last manual proxy check, until handled. */
        val manual: ManualCheck? = null,
    ) {
        val busy: Boolean
            get() = phase == Phase.STARTING ||
                phase == Phase.REFRESHING ||
                phase == Phase.TESTING ||
                phase == Phase.PROBING
    }

    /** How much of the stale cache has been re-measured in this coverage cycle. */
    data class RevalidationProgress(
        val total: Int,
        val checked: Int,
        val removed: Int,
        val pending: Int,
    )

    /** Outcome of probing one proxy the user pasted by hand. */
    data class ManualCheck(
        val phase: Phase,
        val server: String = "",
        val port: Int = 0,
        val latencyMs: Int? = null,
        val transport: String? = null,
    ) {
        enum class Phase { CHECKING, INVALID, VERIFIED, REJECTED }
    }

    private val cached = ProxyCache.load(application)
    private val _state = MutableStateFlow(
        UiState(
            verified = cached?.proxies.orEmpty(),
            scanned = cached?.scanned ?: 0,
            okSources = cached?.okSources ?: 0,
            totalSources = cached?.totalSources ?: 0,
            cachedAt = cached?.savedAt ?: 0L,
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var scanJob: Job? = null
    private var revalidateJob: Job? = null
    private var tickerJob: Job? = null
    private var manualJob: Job? = null
    private var started = false
    private val revalidation = RevalidationQueue()

    fun start(autoConnect: Boolean) {
        if (started) return
        started = true
        startFreshnessTicker()
        scan(autoConnect)
        checkFreshnessNow()
    }

    /**
     * Watches the list for entries that fell out of the freshness window while the
     * app was open, so aged results are re-measured without a scan or restart.
     */
    private fun startFreshnessTicker() {
        tickerJob = viewModelScope.launch {
            while (true) {
                delay(freshnessTickMs)
                checkFreshnessNow()
            }
        }
    }

    /**
     * Queues every stale verified proxy that has not been attempted in this cycle
     * and starts draining the queue in bounded rounds until it is empty.
     */
    internal fun checkFreshnessNow() {
        val now = deps.now()
        val stale = ProxyRanking.ranked(_state.value.verified)
            .filter { ProxyFreshness.isStale(it, now) }
        val added = revalidation.enqueue(stale)
        publishRevalidation()
        if (added > 0 || !revalidation.isIdle()) startCoverage()
    }

    private fun startCoverage() {
        if (revalidateJob?.isActive == true) return
        revalidateJob = viewModelScope.launch {
            while (!revalidation.isIdle()) {
                // The running scan owns the list while it probes; wait it out rather
                // than spending probes on entries that are about to be replaced.
                if (_state.value.phase == Phase.PROBING) {
                    delay(PROBING_PAUSE_MS)
                    continue
                }
                val batch = revalidation.nextBatch()
                if (batch.isEmpty()) break
                val refreshed = runCatching { deps.revalidate(batch) }.getOrDefault(emptyList())
                val removed = applyRevalidation(batch, refreshed)
                revalidation.complete(batch, refreshed, removed)
                publishRevalidation()
            }
        }
    }

    private fun publishRevalidation() {
        _state.update { state ->
            state.copy(
                revalidation = if (revalidation.total == 0) {
                    null
                } else {
                    RevalidationProgress(
                        total = revalidation.total,
                        checked = revalidation.checked,
                        removed = revalidation.removed,
                        pending = revalidation.pending,
                    )
                },
            )
        }
    }

    /** Merges a revalidated batch; returns how many proxies were dropped. */
    private fun applyRevalidation(candidates: List<Proxy>, refreshed: List<Proxy>): Int {
        val current = _state.value
        // While probing, the scan is rebuilding the list from fresh data.
        if (current.phase == Phase.PROBING) return 0

        val merge = ProxyRevalidation.merge(current.verified, candidates, refreshed)
        if (!merge.changed) return 0

        _state.value = current.copy(verified = merge.proxies)
        if (merge.proxies.isEmpty()) {
            ProxyCache.clear(application)
        } else {
            ProxyCache.save(
                application,
                merge.proxies,
                scanned = current.scanned,
                okSources = current.okSources,
                totalSources = current.totalSources,
            )
        }
        return merge.removed.size
    }

    fun scan(autoConnect: Boolean) {
        scanJob?.cancel()
        _state.update {
            it.copy(
                phase = Phase.REFRESHING,
                tested = 0,
                tcpTotal = 0,
                alive = 0,
                probed = 0,
                probeTotal = 0,
                connect = null,
            )
        }

        scanJob = viewModelScope.launch {
            val fetch = deps.fetch()
            if (fetch.proxies.isEmpty()) {
                _state.update {
                    it.copy(
                        phase = Phase.FAILED,
                        okSources = fetch.okSources,
                        totalSources = fetch.totalSources,
                    )
                }
                return@launch
            }

            val reachable = ArrayList<Proxy>()
            _state.update { it.copy(phase = Phase.TESTING, tcpTotal = fetch.proxies.size) }
            deps.testProxies(fetch.proxies).collect { update ->
                update.alive?.let(reachable::add)
                _state.update { it.copy(tested = update.tested, alive = reachable.size) }
            }

            val summary = _state.value.copy(
                scanned = fetch.proxies.size,
                okSources = fetch.okSources,
                totalSources = fetch.totalSources,
            )
            if (reachable.isEmpty()) {
                ProxyCache.clear(application)
                _state.value = summary.copy(phase = Phase.NO_ALIVE, verified = emptyList(), cachedAt = 0L)
                return@launch
            }

            val verified = ArrayList<Proxy>()
            _state.value = summary.copy(
                phase = Phase.PROBING,
                probeTotal = reachable.size,
                probed = 0,
                verified = emptyList(),
                cachedAt = 0L,
            )
            // A proxy is shown only after it answered a real MTProto request.
            deps.verifyProxies(reachable).collect { update ->
                update.verified?.let(verified::add)
                // Keep the list ranked by measured quality while the scan runs, so
                // the best card always names the current leader.
                _state.update {
                    it.copy(probed = update.tested, verified = ProxyRanking.ranked(verified))
                }
            }

            if (verified.isEmpty()) {
                ProxyCache.clear(application)
                _state.value = summary.copy(phase = Phase.NO_VERIFIED, verified = emptyList())
                return@launch
            }

            val ranked = ProxyRanking.ranked(verified)
            ProxyCache.save(
                application,
                ranked,
                scanned = fetch.proxies.size,
                okSources = fetch.okSources,
                totalSources = fetch.totalSources,
            )
            _state.value = summary.copy(
                phase = Phase.DONE,
                verified = ranked,
                connect = if (autoConnect) ProxyRanking.best(verified) else null,
            )
        }
    }

    /**
     * Tests one link or `server:port:secret` line the user pasted, through the
     * same TCP and real MTProto checks as a scan. A verified proxy is merged
     * into the current list (ranked and cached); a dead one changes nothing.
     */
    fun checkManualProxy(input: String) {
        manualJob?.cancel()
        val proxy = ProxyParser.parseSingle(input, MANUAL_SOURCE)
        if (proxy == null) {
            _state.update { it.copy(manual = ManualCheck(ManualCheck.Phase.INVALID)) }
            return
        }
        _state.update {
            it.copy(
                manual = ManualCheck(
                    ManualCheck.Phase.CHECKING,
                    server = proxy.server,
                    port = proxy.port,
                ),
            )
        }
        manualJob = viewModelScope.launch {
            val alive = try {
                deps.testProxies(listOf(proxy)).toList().mapNotNull { it.alive }.firstOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            val verified = if (alive == null) {
                null
            } else {
                try {
                    deps.verifyProxies(listOf(alive)).toList().mapNotNull { it.verified }.firstOrNull()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
            if (verified == null) {
                _state.update {
                    it.copy(
                        manual = ManualCheck(
                            ManualCheck.Phase.REJECTED,
                            server = proxy.server,
                            port = proxy.port,
                        ),
                    )
                }
                return@launch
            }
            val current = _state.value
            val existing = current.verified.firstOrNull { it.key == verified.key }
            // An endpoint a scan already found keeps its feeds and name.
            val entry = if (existing == null) {
                verified
            } else {
                verified.copy(source = existing.source, sources = existing.sources)
            }
            val merged = ProxyRanking.ranked(current.verified.filter { it.key != entry.key } + entry)
            _state.value = current.copy(
                verified = merged,
                manual = ManualCheck(
                    ManualCheck.Phase.VERIFIED,
                    server = entry.server,
                    port = entry.port,
                    latencyMs = entry.latencyMs,
                    transport = entry.transport,
                ),
            )
            ProxyCache.save(
                application,
                merged,
                scanned = current.scanned,
                okSources = current.okSources,
                totalSources = current.totalSources,
            )
        }
    }

    fun manualHandled() {
        _state.update { it.copy(manual = null) }
    }

    /** Stops a running scan and keeps every proxy that was already verified. */
    fun cancel() {
        if (!_state.value.busy) return
        scanJob?.cancel()
        scanJob = null
        _state.update { it.copy(phase = Phase.CANCELLED, connect = null) }
    }

    fun connectHandled() {
        _state.update { it.copy(connect = null) }
    }

    override fun onCleared() {
        tickerJob?.cancel()
        revalidateJob?.cancel()
        super.onCleared()
    }

    companion object {
        const val MANUAL_SOURCE = "لینک دستی"
        private const val DEFAULT_FRESHNESS_TICK_MS = 60_000L
        private const val PROBING_PAUSE_MS = 500L
    }
}
