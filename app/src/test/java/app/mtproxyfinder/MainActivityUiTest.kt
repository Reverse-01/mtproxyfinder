package app.mtproxyfinder

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Renders the real activity offline and proves its main states. Every state is
 * also rendered for a small phone, a wide tablet, landscape and night mode with
 * 1.3x font scale; PNGs land in app/build/ui-screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainActivityUiTest {

    private lateinit var app: Application
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prepareScreen()
        AppDependencies.update = quietUpdates()
    }

    @After
    fun tearDown() {
        destroyScreen()
        AppDependencies.scan = ScanDependencies()
        AppDependencies.update = UpdateDependencies()
    }

    /** The updater must never touch GitHub while a scan state is being rendered. */
    private fun quietUpdates() = UpdateDependencies(
        currentVersion = "2.3",
        check = { UpdateCheck.UpToDate },
        download = { _, _, _ -> error("no update download expected") },
    )

    @Test
    fun showsCachedVerifiedProxiesWhileRefreshing() = renderCachedResults("normal")

    @Test
    fun showsTcpAndMtProtoProgressWithTheVerifiedProxy() = renderScanProgress("normal")

    @Test
    fun rendersScanDoneState() = renderScanDone("normal")

    @Test
    fun rendersLoadingStateWithoutCache() = renderLoading("normal")

    @Test
    fun rendersFetchFailureWithoutCrashing() = renderFetchError("normal")

    @Test
    fun rendersNoAliveStateAfterTcpStage() = renderNoAlive("normal")

    @Test
    fun rendersNoVerifiedStateAndNeverShowsUnprovenProxies() = renderNoVerified("normal")

    @Test
    fun keepsCachedResultsWhenRefreshFails() = renderRefreshFailed("normal")

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun rendersEveryStateOnSmallPhone() = renderAllStates("small")

    @Test
    @Config(qualifiers = "w600dp-h960dp-mdpi")
    fun rendersEveryStateOnTablet() = renderAllStates("tablet")

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-mdpi")
    fun rendersEveryStateInLandscape() = renderAllStates("landscape")

    @Test
    @Config(qualifiers = "w411dp-h891dp-night-xxhdpi", fontScale = 1.3f)
    fun rendersEveryStateAtNightWithLargeFont() = renderAllStates("night-large")

    @Test
    fun autoConnectOpensTheBestProxyWhenEnabled() {
        prepareScreen()
        val only = proxy("best.example.com")
        val verified = only.copy(
            latencyMs = 175,
            transport = "fakeTLS",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = System.currentTimeMillis(),
        )
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(only), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = only)) },
            prober = { flowOf(MtProtoProber.Update(tested = 1, total = 1, verified = verified)) },
        )

        launch()

        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started?.action)
        assertEquals(verified.tgLink, started?.data.toString())
    }

    @Test
    fun autoConnectDoesNothingWhenDisabled() {
        prepareScreen()
        val only = proxy("quiet.example.com")
        val verified = only.copy(
            latencyMs = 175,
            transport = "fakeTLS",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = System.currentTimeMillis(),
        )
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(only), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = only)) },
            prober = { flowOf(MtProtoProber.Update(tested = 1, total = 1, verified = verified)) },
        )
        setAutoConnect(false)

        launch()

        assertEquals(activity.getString(R.string.status_done, 1, 1, 7, 8), status().text.toString())
        assertNull(shadowOf(app).nextStartedActivity)
        assertLayoutFits("auto-connect-off", "09-auto-connect-off")
    }

    @Test
    fun autoConnectSwitchPersistsAfterRecreation() {
        prepareScreen()
        launch()

        assertTrue(autoSwitch().isChecked)
        autoSwitch().performClick()
        idle()
        assertFalse(autoSwitch().isChecked)
        assertFalse(prefs(SETTINGS).getBoolean(KEY_AUTO_CONNECT, true))

        controller.pause().stop().destroy()
        idle()
        launch()

        assertFalse(autoSwitch().isChecked)
        assertFalse(prefs(SETTINGS).getBoolean(KEY_AUTO_CONNECT, true))
    }

    @Test
    fun retryActionStartsANewScan() {
        prepareScreen()
        var fetches = 0
        installDeps(
            fetch = {
                fetches++
                ProxyRepository.FetchResult(
                    proxies = emptyList(),
                    okSources = 0,
                    totalSources = 8,
                    errors = listOf("offline"),
                )
            },
        )

        launch()

        assertEquals(1, fetches)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(activity.getString(R.string.state_error_title), stateTitle().text.toString())

        stateAction().performClick()
        idle()

        assertEquals(2, fetches)
        assertEquals(activity.getString(R.string.state_error_title), stateTitle().text.toString())
    }

    @Test
    fun stopButtonCancelsARunningScanAndKeepsPartialResults() {
        prepareScreen()
        val alive = proxy("cancel.example.com")
        val verified = alive.copy(
            latencyMs = 200,
            transport = "fakeTLS",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = System.currentTimeMillis(),
        )
        val gate = CompletableDeferred<Unit>()
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(alive), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = alive)) },
            prober = {
                flow {
                    emit(MtProtoProber.Update(tested = 1, total = 1, verified = verified))
                    gate.await()
                }
            },
        )
        setAutoConnect(false)

        launch()
        awaitItemCount(1)
        assertEquals(activity.getString(R.string.stop_scan), scanButton().text.toString())

        scanButton().performClick()
        idle()

        assertEquals(activity.getString(R.string.status_cancelled, 1), status().text.toString())
        assertEquals(View.GONE, progress().visibility)
        assertEquals(activity.getString(R.string.scan), scanButton().text.toString())
        assertTrue(scanButton().isEnabled)
        assertEquals(1, list().adapter?.itemCount)
        assertEquals(View.VISIBLE, list().visibility)
    }

    @Test
    fun cancellingAnEmptyScanShowsTheCancelledStateAndCanRestart() {
        prepareScreen()
        var fetches = 0
        val gate = CompletableDeferred<Unit>()
        installDeps(
            fetch = {
                fetches++
                gate.await()
                ProxyRepository.FetchResult(emptyList(), okSources = 0, totalSources = 8)
            },
        )

        launch()

        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.stop_scan), stateAction().text.toString())

        stateAction().performClick()
        idle()

        assertEquals(1, fetches)
        assertEquals(activity.getString(R.string.state_cancelled_title), stateTitle().text.toString())
        assertEquals(activity.getString(R.string.state_cancelled_message), stateMessage().text.toString())
        assertEquals(activity.getString(R.string.scan_again), stateAction().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)

        stateAction().performClick()
        idle()

        assertEquals("restarting after a stop must fetch again", 2, fetches)
        assertEquals(activity.getString(R.string.status_fetching), status().text.toString())
        assertEquals(activity.getString(R.string.stop_scan), stateAction().text.toString())
    }

    @Test
    fun staleCacheIsMarkedWhileItIsBeingRevalidated() {
        prepareScreen()
        val old = System.currentTimeMillis() - 3 * 60 * 60 * 1000L
        ProxyCache.save(
            app,
            listOf(
                Proxy(
                    "stale.example.com",
                    443,
                    SIMPLE_SECRET,
                    "cache",
                    latencyMs = 200,
                    transport = "secure",
                    probeOkSamples = 2,
                    probeAttempts = 2,
                    measuredAt = old,
                ),
            ),
            scanned = 40,
            okSources = 7,
            totalSources = 8,
        )
        installDeps(fetch = { awaitCancellation() }, revalidate = { awaitCancellation() })

        launch()
        awaitItemCount(1)
        forceRelayout()

        assertEquals(View.VISIBLE, bestCard().visibility)
        assertEquals(activity.getString(R.string.freshness_stale), bestFreshness().text.toString())
        val firstRow = requireNotNull(list().getChildAt(0))
        assertEquals(
            activity.getString(R.string.row_meta_stale, 443, "secure"),
            firstRow.findViewById<TextView>(R.id.meta).text.toString(),
        )
    }

    @Test
    fun revalidationPromotesFreshResultsAndDropsDeadCachedProxies() {
        prepareScreen()
        val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        val dead = Proxy(
            "dead.example.com",
            443,
            SIMPLE_SECRET,
            "cache",
            latencyMs = 120,
            transport = "fakeTLS",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = old,
        )
        val alive = Proxy(
            "alive.example.com",
            8443,
            DD_SECRET,
            "cache",
            latencyMs = 900,
            transport = "secure",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = old,
        )
        ProxyCache.save(app, listOf(dead, alive), scanned = 40, okSources = 7, totalSources = 8)
        var revalidated: List<Proxy> = emptyList()
        installDeps(
            fetch = { awaitCancellation() },
            revalidate = { candidates ->
                revalidated = candidates
                listOf(
                    alive.copy(
                        latencyMs = 240,
                        probeOkSamples = 2,
                        probeAttempts = 2,
                        measuredAt = System.currentTimeMillis(),
                    ),
                )
            },
        )

        launch()
        awaitItemCount(1)
        forceRelayout()

        assertEquals("both stale entries go through revalidation", 2, revalidated.size)
        assertEquals("alive.example.com", bestServer().text.toString())
        assertEquals("240 ms", bestPing().text.toString())
        assertEquals(activity.getString(R.string.freshness_now), bestFreshness().text.toString())
        assertEquals(1, list().adapter?.itemCount)

        val vm = ViewModelProvider(activity)[ScanViewModel::class.java]
        assertEquals(listOf("alive.example.com"), vm.state.value.verified.map { it.server })
        assertEquals(
            "the dead proxy must not survive in the cache either",
            listOf("alive.example.com"),
            requireNotNull(ProxyCache.load(app)).proxies.map { it.server },
        )
    }

    @Test
    fun everyStaleCachedProxyIsRevalidatedAcrossRounds() {
        prepareScreen()
        val old = System.currentTimeMillis() - 3 * 60 * 60 * 1000L
        val cached = (1..10).map { index ->
            Proxy(
                "stale$index.example.com",
                443,
                SIMPLE_SECRET,
                "cache",
                latencyMs = 100 + index,
                transport = "secure",
                probeOkSamples = 2,
                probeAttempts = 2,
                measuredAt = old,
            )
        }
        ProxyCache.save(app, cached, scanned = 40, okSources = 7, totalSources = 8)
        val batches = mutableListOf<List<String>>()
        installDeps(
            fetch = { awaitCancellation() },
            revalidate = { batch ->
                batches += batch.map { it.server }
                batch
                    .filterIndexed { index, _ -> index % 2 == 0 }
                    .map {
                        it.copy(
                            latencyMs = 150,
                            probeOkSamples = 2,
                            probeAttempts = 2,
                            measuredAt = System.currentTimeMillis(),
                        )
                    }
            },
        )

        launch()
        awaitCoverage(10)
        forceRelayout()

        assertEquals("every stale entry is checked exactly once", 10, batches.flatten().size)
        assertEquals("no duplicate revalidation", 10, batches.flatten().toSet().size)
        assertTrue("coverage must run in bounded rounds", batches.size >= 2)
        assertTrue(
            "a round must stay within the batch limit: ${batches.map { it.size }}",
            batches.all { it.size <= ProxyRevalidator.LIMIT },
        )

        val progress = viewModel().state.value.revalidation
        assertEquals(10, progress?.total)
        assertEquals(10, progress?.checked)
        assertEquals(5, progress?.removed)
        assertEquals(0, progress?.pending)
        assertEquals(5, viewModel().state.value.verified.size)
        assertEquals(View.VISIBLE, revalidateStatus().visibility)
        assertEquals(
            activity.getString(R.string.revalidation_progress, 10, 10, 5, 0),
            revalidateStatus().text.toString(),
        )
    }

    @Test
    fun aProxyThatAgesOutDuringTheSessionIsRevalidatedAgain() {
        prepareScreen()
        var clock = System.currentTimeMillis()
        val cached = Proxy(
            "aging.example.com",
            443,
            SIMPLE_SECRET,
            "cache",
            latencyMs = 200,
            transport = "secure",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = clock,
        )
        ProxyCache.save(app, listOf(cached), scanned = 40, okSources = 7, totalSources = 8)
        var calls = 0
        installDeps(
            fetch = { awaitCancellation() },
            revalidate = { batch ->
                calls++
                batch.map {
                    it.copy(
                        latencyMs = 180,
                        probeOkSamples = 2,
                        probeAttempts = 2,
                        measuredAt = clock,
                    )
                }
            },
            now = { clock },
        )

        launch()
        idle()
        assertEquals("fresh cache must not be revalidated on launch", 0, calls)
        assertEquals(View.GONE, revalidateStatus().visibility)

        clock += ProxyFreshness.STALE_AFTER_MS + 60_000L
        viewModel().checkFreshnessNow()
        awaitCoverage(1)

        assertEquals("the aged entry was revalidated once", 1, calls)
        assertEquals(clock, viewModel().state.value.verified.single().measuredAt)
        assertEquals("180 ms", bestPing().text.toString())
        assertEquals(
            activity.getString(R.string.revalidation_progress, 1, 1, 0, 0),
            revalidateStatus().text.toString(),
        )
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land-mdpi")
    fun wideLayoutKeepsHeaderAndFooterFixedAndScrollsTheListIndependently() {
        prepareScreen()
        val cached = (1..14).map { index ->
            Proxy(
                "host$index.example.com",
                443 + index,
                SIMPLE_SECRET,
                "cache",
                latencyMs = 150 + index,
                transport = "secure",
                probeOkSamples = 2,
                probeAttempts = 2,
                measuredAt = System.currentTimeMillis(),
            )
        }
        ProxyCache.save(app, cached, scanned = 14, okSources = 7, totalSources = 8)
        installDeps(fetch = { awaitCancellation() })
        setAutoConnect(false)

        launch()
        awaitItemCount(14)
        forceRelayout()

        assertTrue("expected the wide two-pane layout", isWide())
        assertTrue(
            "proxy list should overflow its pane (h=${list().height} w=${list().width}" +
                " range=${list().computeVerticalScrollRange()}" +
                " extent=${list().computeVerticalScrollExtent()})",
            list().canScrollVertically(1),
        )
        val headerBefore = location(title())
        val footerBefore = location(aboutSection())
        val listScrollBefore = list().computeVerticalScrollOffset()

        list().scrollBy(0, 240)
        idle()

        assertTrue(
            "proxy list did not scroll (before=$listScrollBefore after=${list().computeVerticalScrollOffset()})",
            list().computeVerticalScrollOffset() > listScrollBefore,
        )
        assertArrayEquals("header moved while scrolling the list", headerBefore, location(title()))
        assertArrayEquals("footer moved while scrolling the list", footerBefore, location(aboutSection()))
        assertNull(
            "the list must not live inside the right pane scroll",
            rootScroll().findViewById(R.id.proxy_list),
        )
        assertWideLayoutFits("wide-land")
        assertLayoutFits("wide-land", "10-wide-two-pane")
    }

    // ---------------------------------------------------------------- scenarios

    private fun renderAllStates(prefix: String) {
        renderCachedResults(prefix)
        renderScanProgress(prefix)
        renderScanningEmpty(prefix)
        renderScanDone(prefix)
        renderLoading(prefix)
        renderFetchError(prefix)
        renderNoAlive(prefix)
        renderNoVerified(prefix)
        renderRefreshFailed(prefix)
        renderCancelled(prefix)
    }

    private fun renderCachedResults(prefix: String) {
        prepareScreen()
        ProxyCache.save(
            app,
            listOf(
                Proxy(
                    "fast.example.com",
                    443,
                    SIMPLE_SECRET,
                    "cache",
                    sources = listOf("cache", "mirror"),
                    latencyMs = 210,
                    transport = "secure",
                    probeOkSamples = 2,
                    probeAttempts = 2,
                    measuredAt = System.currentTimeMillis(),
                ),
                Proxy(
                    "slow.example.com",
                    8443,
                    DD_SECRET,
                    "cache",
                    latencyMs = 480,
                    transport = "obfuscated2",
                    probeOkSamples = 1,
                    probeAttempts = 2,
                    measuredAt = System.currentTimeMillis(),
                ),
            ),
            scanned = 120,
            okSources = 7,
            totalSources = 8,
        )
        installDeps(fetch = { awaitCancellation() })

        val loaded = ProxyCache.load(app)
        assertEquals(2, loaded?.proxies?.size)
        launch()
        val vm = ViewModelProvider(activity)[ScanViewModel::class.java]
        assertEquals("view model cache", 2, vm.state.value.verified.size)

        awaitItemCount(2)
        assertEquals(View.VISIBLE, bestCard().visibility)
        assertEquals("fast.example.com", bestServer().text.toString())
        assertEquals(
            activity.getString(R.string.best_meta_quality, 443, "secure", 2, 2, "cache +1"),
            bestMeta().text.toString(),
        )
        assertEquals("2", statsVerified().text.toString())
        assertEquals("345 ms", statsLatency().text.toString())
        assertEquals("7/8", statsSources().text.toString())
        assertEquals(View.VISIBLE, listHeader().visibility)
        assertEquals("2", listCount().text.toString())
        assertEquals(View.GONE, stateCard().visibility)
        assertEquals(View.VISIBLE, list().visibility)
        assertEquals(View.GONE, listEmptyCard().visibility)
        assertEquals(View.VISIBLE, statusPanel().visibility)
        assertEquals(
            activity.getString(
                R.string.status_cached_refreshing,
                activity.getString(R.string.time_now),
            ),
            status().text.toString(),
        )
        assertEquals(View.VISIBLE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        assertEquals(activity.getString(R.string.stop_scan), scanButton().text.toString())
        capture(prefix, "01-cached-results.png")
        assertLayoutFits(prefix, "01-cached-results")
    }

    private fun renderScanProgress(prefix: String) {
        prepareScreen()
        val first = Proxy("one.example.com", 443, SIMPLE_SECRET, "live", tcpMs = 80)
        val second = Proxy("two.example.com", 443, DD_SECRET, "live", tcpMs = 95)
        val verified = second.copy(
            latencyMs = 260,
            transport = "secure",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = System.currentTimeMillis(),
        )
        val gate = CompletableDeferred<Unit>()
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(first, second), okSources = 7, totalSources = 8) },
            tester = {
                flowOf(
                    ProxyTester.Update(tested = 1, total = 2, alive = first),
                    ProxyTester.Update(tested = 2, total = 2, alive = second),
                )
            },
            prober = {
                flow {
                    emit(MtProtoProber.Update(tested = 1, total = 2, verified = verified))
                    gate.await()
                }
            },
        )
        setAutoConnect(false)
        launch()

        assertEquals(activity.getString(R.string.status_probing, 1, 2, 1), status().text.toString())
        assertEquals(2, progress().max)
        assertEquals(1, progress().progress)
        assertEquals(1, list().adapter?.itemCount)
        assertEquals("two.example.com", bestServer().text.toString())
        assertTrue(scanButton().isEnabled)
        assertEquals(activity.getString(R.string.stop_scan), scanButton().text.toString())
        capture(prefix, "02-scan-progress.png")
        assertLayoutFits(prefix, "02-scan-progress")

        gate.complete(Unit)
        idle()
        assertEquals(activity.getString(R.string.status_done, 2, 1, 7, 8), status().text.toString())
        assertEquals(View.GONE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        assertEquals(activity.getString(R.string.scan), scanButton().text.toString())
    }

    private fun renderScanDone(prefix: String) {
        prepareScreen()
        val only = proxy("done.example.com")
        val verified = only.copy(
            latencyMs = 175,
            transport = "fakeTLS",
            probeOkSamples = 2,
            probeAttempts = 2,
            measuredAt = System.currentTimeMillis(),
        )
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(only), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = only)) },
            prober = { flowOf(MtProtoProber.Update(tested = 1, total = 1, verified = verified)) },
        )
        setAutoConnect(false)
        launch()

        assertEquals(activity.getString(R.string.status_done, 1, 1, 7, 8), status().text.toString())
        assertNull(shadowOf(app).nextStartedActivity)
        awaitItemCount(1)
        assertEquals("1", statsVerified().text.toString())
        assertEquals("175 ms", statsLatency().text.toString())
        assertEquals("7/8", statsSources().text.toString())
        assertEquals(View.VISIBLE, listHeader().visibility)
        assertEquals("1", listCount().text.toString())
        assertEquals(View.GONE, stateCard().visibility)
        assertEquals(View.VISIBLE, list().visibility)
        assertEquals(View.GONE, listEmptyCard().visibility)
        assertEquals(View.VISIBLE, statusPanel().visibility)
        // The suggestion is labelled and carries the measured quality, and the
        // ranked list starts at rank 1.
        assertEquals(activity.getString(R.string.best_title), bestLabel().text.toString())
        assertEquals(
            activity.getString(R.string.best_meta_quality, 443, "fakeTLS", 2, 2, "test"),
            bestMeta().text.toString(),
        )
        assertEquals(activity.getString(R.string.freshness_now), bestFreshness().text.toString())
        forceRelayout()
        val firstRow = requireNotNull(list().getChildAt(0)) { "no ranked row was rendered" }
        assertEquals("1", firstRow.findViewById<TextView>(R.id.rank).text.toString())
        capture(prefix, "03-scan-done.png")
        assertLayoutFits(prefix, "03-scan-done")
    }

    private fun renderLoading(prefix: String) {
        prepareScreen()
        launch()

        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(activity.getString(R.string.status_fetching), status().text.toString())
        assertEquals(activity.getString(R.string.stat_empty), statsVerified().text.toString())
        assertEquals(activity.getString(R.string.stat_empty), statsLatency().text.toString())
        assertEquals(activity.getString(R.string.stat_empty), statsSources().text.toString())
        assertEquals(View.GONE, listHeader().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_scanning_fetching_title), stateTitle().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(activity.getString(R.string.stop_scan), stateAction().text.toString())
        assertEquals(View.GONE, scanButton().visibility)
        assertEquals(View.VISIBLE, statusPanel().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        assertTrue(progress().isIndeterminate)
        assertEquals(View.VISIBLE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        capture(prefix, "04-loading.png")
        assertLayoutFits(prefix, "04-loading")
    }

    private fun renderFetchError(prefix: String) {
        prepareScreen()
        installDeps(
            fetch = {
                ProxyRepository.FetchResult(
                    proxies = emptyList(),
                    okSources = 0,
                    totalSources = 8,
                    errors = listOf("source: timeout"),
                )
            },
        )
        launch()

        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_error_title), stateTitle().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(View.GONE, statusPanel().visibility)
        assertEquals(View.GONE, scanButton().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        assertEquals(activity.getString(R.string.status_fetch_failed), status().text.toString())
        assertEquals(View.GONE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        capture(prefix, "05-fetch-error.png")
        assertLayoutFits(prefix, "05-fetch-error")
    }

    private fun renderNoAlive(prefix: String) {
        prepareScreen()
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(proxy("dead.example.com")), okSources = 7, totalSources = 8) },
            tester = { emptyFlow() },
        )
        launch()

        assertEquals(activity.getString(R.string.status_no_alive), status().text.toString())
        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_no_alive_title), stateTitle().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(View.GONE, statusPanel().visibility)
        assertEquals(View.GONE, scanButton().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        assertEquals(View.GONE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        capture(prefix, "06-no-alive.png")
        assertLayoutFits(prefix, "06-no-alive")
    }

    private fun renderNoVerified(prefix: String) {
        prepareScreen()
        val alive = proxy("open-port.example.com")
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(alive), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = alive)) },
            prober = { emptyFlow() },
        )
        launch()

        assertEquals(activity.getString(R.string.status_no_verified), status().text.toString())
        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_no_verified_title), stateTitle().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(View.GONE, statusPanel().visibility)
        assertEquals(View.GONE, scanButton().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        assertEquals(View.GONE, progress().visibility)
        assertTrue(scanButton().isEnabled)
        capture(prefix, "07-no-verified.png")
        assertLayoutFits(prefix, "07-no-verified")
    }

    private fun renderScanningEmpty(prefix: String) {
        prepareScreen()
        val first = proxy("scan-a.example.com")
        val second = proxy("scan-b.example.com")
        val gate = CompletableDeferred<Unit>()
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(first, second), okSources = 7, totalSources = 8) },
            tester = {
                flowOf(
                    ProxyTester.Update(tested = 1, total = 2, alive = first),
                    ProxyTester.Update(tested = 2, total = 2, alive = second),
                )
            },
            prober = {
                flow {
                    emit(MtProtoProber.Update(tested = 0, total = 2, verified = null))
                    gate.await()
                }
            },
        )
        setAutoConnect(false)
        launch()

        assertEquals(activity.getString(R.string.status_probing, 0, 2, 0), status().text.toString())
        assertEquals(2, progress().max)
        assertEquals(0, progress().progress)
        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_scanning_probing_title), stateTitle().text.toString())
        assertEquals(activity.getString(R.string.state_scanning_probing_message), stateMessage().text.toString())
        assertEquals(View.VISIBLE, stateAction().visibility)
        assertEquals(activity.getString(R.string.stop_scan), stateAction().text.toString())
        assertEquals(View.VISIBLE, statusPanel().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        assertEquals(View.GONE, listHeader().visibility)
        capture(prefix, "09-scanning-empty.png")
        assertLayoutFits(prefix, "09-scanning-empty")

        gate.complete(Unit)
        idle()
    }

    private fun renderCancelled(prefix: String) {
        prepareScreen()
        val alive = proxy("cancel.example.com")
        val gate = CompletableDeferred<Unit>()
        installDeps(
            fetch = { ProxyRepository.FetchResult(listOf(alive), okSources = 7, totalSources = 8) },
            tester = { flowOf(ProxyTester.Update(tested = 1, total = 1, alive = alive)) },
            prober = {
                flow {
                    emit(MtProtoProber.Update(tested = 0, total = 1, verified = null))
                    gate.await()
                }
            },
        )
        setAutoConnect(false)
        launch()

        assertEquals(activity.getString(R.string.stop_scan), stateAction().text.toString())
        stateAction().performClick()
        idle()

        assertEquals(0, list().adapter?.itemCount)
        assertEquals(View.GONE, bestCard().visibility)
        assertEquals(View.VISIBLE, stateCard().visibility)
        assertEquals(activity.getString(R.string.state_cancelled_title), stateTitle().text.toString())
        assertEquals(activity.getString(R.string.state_cancelled_message), stateMessage().text.toString())
        assertEquals(activity.getString(R.string.scan_again), stateAction().text.toString())
        assertEquals(View.GONE, progress().visibility)
        assertEquals(View.GONE, statusPanel().visibility)
        assertEquals(if (isWide()) View.VISIBLE else View.GONE, listEmptyCard().visibility)
        capture(prefix, "10-cancelled.png")
        assertLayoutFits(prefix, "10-cancelled")
    }

    private fun renderRefreshFailed(prefix: String) {
        prepareScreen()
        ProxyCache.save(
            app,
            listOf(proxy("cached.example.com", latency = 150)),
            scanned = 50,
            okSources = 6,
            totalSources = 8,
        )
        installDeps(
            fetch = {
                ProxyRepository.FetchResult(
                    proxies = emptyList(),
                    okSources = 0,
                    totalSources = 8,
                    errors = listOf("offline"),
                )
            },
        )
        launch()

        awaitItemCount(1)
        assertEquals(View.VISIBLE, bestCard().visibility)
        assertEquals(View.GONE, stateCard().visibility)
        assertEquals(View.VISIBLE, listHeader().visibility)
        assertEquals(View.VISIBLE, list().visibility)
        assertEquals(View.GONE, listEmptyCard().visibility)
        assertEquals(View.VISIBLE, statusPanel().visibility)
        assertEquals(activity.getString(R.string.status_refresh_failed), status().text.toString())
        assertTrue(scanButton().isEnabled)
        capture(prefix, "08-refresh-failed.png")
        assertLayoutFits(prefix, "08-refresh-failed")
    }

    // ------------------------------------------------------------------ helpers

    private fun prepareScreen() {
        destroyScreen()
        prefs(SETTINGS).edit().clear().commit()
        prefs(CACHE).edit().clear().commit()
        installDeps()
    }

    private fun destroyScreen() {
        if (this::controller.isInitialized) {
            runCatching { controller.pause().stop().destroy() }
        }
        if (this::activity.isInitialized) {
            runCatching { activity.viewModelStore.clear() }
        }
    }

    private fun launch() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
        idle()
    }

    private fun installDeps(
        fetch: suspend () -> ProxyRepository.FetchResult = { awaitCancellation() },
        tester: (List<Proxy>) -> Flow<ProxyTester.Update> = { emptyFlow() },
        prober: (List<Proxy>) -> Flow<MtProtoProber.Update> = { emptyFlow() },
        revalidate: suspend (List<Proxy>) -> List<Proxy> = { awaitCancellation() },
        now: () -> Long = System::currentTimeMillis,
    ) {
        AppDependencies.scan = ScanDependencies(
            fetch = fetch,
            testProxies = tester,
            verifyProxies = prober,
            revalidate = revalidate,
            now = now,
        )
    }

    private fun setAutoConnect(enabled: Boolean) {
        prefs(SETTINGS).edit().putBoolean(KEY_AUTO_CONNECT, enabled).commit()
    }

    private fun proxy(server: String, latency: Int? = null): Proxy =
        Proxy(server, 443, SIMPLE_SECRET, "test", latencyMs = latency, tcpMs = 90)

    private fun list(): RecyclerView = activity.findViewById(R.id.proxy_list)
    private fun bestCard(): View = activity.findViewById(R.id.best_card)
    private fun bestServer(): TextView = activity.findViewById(R.id.best_server)
    private fun bestMeta(): TextView = activity.findViewById(R.id.best_meta)
    private fun bestFreshness(): TextView = activity.findViewById(R.id.best_freshness)
    private fun revalidateStatus(): TextView = activity.findViewById(R.id.revalidate_status)
    private fun viewModel(): ScanViewModel = ViewModelProvider(activity)[ScanViewModel::class.java]
    private fun bestPing(): TextView = activity.findViewById(R.id.best_ping)
    private fun bestLabel(): TextView = activity.findViewById(R.id.best_label)
    private fun statsVerified(): TextView = activity.findViewById(R.id.stats_verified)
    private fun statsLatency(): TextView = activity.findViewById(R.id.stats_latency)
    private fun statsSources(): TextView = activity.findViewById(R.id.stats_sources)
    private fun listHeader(): View = activity.findViewById(R.id.list_header)
    private fun listCount(): TextView = activity.findViewById(R.id.list_count)
    private fun status(): TextView = activity.findViewById(R.id.status)
    private fun progress(): LinearProgressIndicator = activity.findViewById(R.id.progress)
    private fun scanButton(): MaterialButton = activity.findViewById(R.id.scan_button)
    private fun autoSwitch(): MaterialSwitch = activity.findViewById(R.id.auto_switch)
    private fun stateCard(): View = activity.findViewById(R.id.state_card)
    private fun stateTitle(): TextView = activity.findViewById(R.id.state_title)
    private fun stateMessage(): TextView = activity.findViewById(R.id.state_message)
    private fun stateAction(): MaterialButton = activity.findViewById(R.id.state_action)
    private fun listEmptyCard(): View = activity.findViewById(R.id.list_empty_card)
    private fun statusPanel(): View = activity.findViewById(R.id.status_panel)
    private fun rootScroll(): NestedScrollView = activity.findViewById(R.id.root_scroll)
    private fun title(): View = activity.findViewById(R.id.title)
    private fun aboutSection(): View = activity.findViewById(R.id.about_section)

    private fun isWide(): Boolean =
        activity.resources.configuration.screenWidthDp >= 600

    private fun location(view: View): IntArray =
        IntArray(2).also(view::getLocationOnScreen)

    /** True when the view and every ancestor up to the content is visible. */
    private fun effectivelyVisible(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            if (current.id == R.id.content) return true
            current = current.parent as? View
        }
        return view.visibility == View.VISIBLE
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** ListAdapter computes diffs on a background executor; wait for that diff. */
    private fun awaitCoverage(expectedChecked: Int) {
        val deadline = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val progress = viewModel().state.value.revalidation
            if (progress != null && progress.checked == expectedChecked && progress.pending == 0) return
            Thread.sleep(10)
        }
        val progress = viewModel().state.value.revalidation
        assertEquals("coverage did not finish: $progress", expectedChecked, progress?.checked)
        assertEquals(0, progress?.pending)
    }

    private fun awaitItemCount(expected: Int) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (list().adapter?.itemCount == expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, list().adapter?.itemCount)
    }

    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)

    private fun capture(prefix: String, name: String, relayout: Boolean = true) {
        if (relayout) forceRelayout()
        idle()
        val metrics = activity.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val decor = activity.window.decorView

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        val directory = File("build/ui-screenshots").apply { mkdirs() }
        val file = File(directory, "$prefix-$name")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        assertTrue("screenshot was not written: $file", file.length() > 0)
    }

    /** No overlap, no horizontal overflow, and dense layouts stay reachable. */
    private fun assertLayoutFits(prefix: String, name: String) {
        idle()
        val content = activity.findViewById<View>(R.id.content)
        val scroll = rootScroll()
        assertTrue("$prefix: content was not laid out", content.width > 0 && content.height > 0)
        assertTrue("$prefix: scroll view was not laid out", scroll.width > 0 && scroll.height > 0)
        assertEquals("$prefix: initial scroll should be at the top", 0, scroll.scrollY)

        if (isWide()) {
            assertWideLayoutFits(prefix)
            return
        }

        val ordered = listOf(
            R.id.title,
            R.id.subtitle,
            R.id.stats_card,
            R.id.best_card,
            R.id.state_card,
            R.id.scan_button,
            R.id.auto_switch,
            R.id.progress,
            R.id.status,
            R.id.list_header,
            R.id.list_empty_card,
            R.id.proxy_list,
            R.id.about_section,
        )
        // Title/subtitle live inside the header row, so compare screen positions
        // instead of parent-relative coordinates.
        val contentLocation = IntArray(2)
        content.getLocationOnScreen(contentLocation)
        var previousBottom = contentLocation[1]
        for (id in ordered) {
            val view = activity.findViewById<View>(id)
            if (!effectivelyVisible(view)) continue
            assertTrue("$prefix: view $id has no size", view.width > 0 && view.height > 0)
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val left = location[0] - contentLocation[0]
            val top = location[1] - contentLocation[1]
            val label = activity.resources.getResourceEntryName(id)
            assertTrue("$prefix: $label overflows left", left >= 0)
            assertTrue("$prefix: $label overflows right", left + view.width <= content.width)
            assertTrue("$prefix: $label overlaps the previous block", top >= previousBottom - contentLocation[1] - 1)
            previousBottom = location[1] + view.height
        }

        val footer = aboutSection()
        for (id in listOf(R.id.about_title, R.id.about_creator_label, R.id.about_creator)) {
            val view = activity.findViewById<View>(id)
            val label = activity.resources.getResourceEntryName(id)
            val bounds = "$label[l=${view.left},r=${view.right},w=${view.width}]" +
                " footer[w=${footer.width}]"
            assertTrue("$prefix: footer $bounds has no size", view.width > 0 && view.height > 0)
            assertTrue("$prefix: footer $bounds overflows left", view.left >= 0)
            assertTrue("$prefix: footer $bounds overflows right", view.right <= footer.width)
        }

        if (content.height > scroll.height + 1) {
            assertTrue(
                "$prefix: content is taller than the viewport but cannot scroll",
                scroll.canScrollVertically(1),
            )
            scroll.fullScroll(View.FOCUS_DOWN)
            idle()
            val scrollLocation = location(scroll)
            val footerLocation = location(footer)
            assertTrue("$prefix: footer is above the viewport", footerLocation[1] >= scrollLocation[1])
            assertTrue(
                "$prefix: footer is clipped at the bottom",
                footerLocation[1] + footer.height <= scrollLocation[1] + scroll.height + 1,
            )
            // Also keep a render of the lower half for configurations where the
            // whole screen does not fit.
            capture(prefix, "$name-bottom.png", relayout = false)
            scroll.fullScroll(View.FOCUS_UP)
            idle()
        }
    }

    /** Wide screens must use two panes with a fixed header, footer and list. */
    private fun assertWideLayoutFits(prefix: String) {
        idle()
        val content = activity.findViewById<View>(R.id.content)
        val rightPane = rootScroll()
        val footer = aboutSection()
        val heading = title()
        assertTrue("$prefix: wide content was not laid out", content.width > 0 && content.height > 0)
        assertTrue("$prefix: wide right pane was not laid out", rightPane.width > 0 && rightPane.height > 0)
        assertTrue("$prefix: wide footer was not laid out", footer.width > 0 && footer.height > 0)
        assertEquals("$prefix: wide right pane should start at the top", 0, rightPane.scrollY)

        val contentLocation = location(content)
        val rightPaneLocation = location(rightPane)
        val footerLocation = location(footer)
        val headingLocation = location(heading)
        val decorHeight = activity.window.decorView.height
        assertTrue("$prefix: header is off screen", headingLocation[1] >= 0)
        assertTrue(
            "$prefix: header is below the content",
            headingLocation[1] + heading.height <= contentLocation[1] + 1,
        )
        assertTrue(
            "$prefix: footer is clipped at the bottom",
            footerLocation[1] + footer.height <= decorHeight + 1,
        )
        assertTrue(
            "$prefix: the right pane overlaps the footer",
            rightPaneLocation[1] + rightPane.height <= footerLocation[1] + 1,
        )
        assertNull(
            "$prefix: the proxy list must not be inside the right pane scroll",
            rightPane.findViewById(R.id.proxy_list),
        )

        val right = if (effectivelyVisible(stateCard())) stateCard() else bestCard()
        val left = if (effectivelyVisible(list())) list() else listEmptyCard()
        assertTrue("$prefix: no right pane card is visible", effectivelyVisible(right))
        assertTrue("$prefix: no left pane content is visible", effectivelyVisible(left))
        assertTrue("$prefix: right pane card has no size", right.width > 0 && right.height > 0)
        assertTrue("$prefix: left pane content has no size", left.width > 0 && left.height > 0)

        val rightLocation = location(right)
        val leftLocation = location(left)
        assertTrue(
            "$prefix: panes overlap horizontally",
            rightLocation[0] >= leftLocation[0] + left.width - 1,
        )
        assertTrue(
            "$prefix: right pane is not the right-most column",
            rightLocation[0] + right.width / 2 > contentLocation[0] + content.width / 2,
        )
        assertTrue(
            "$prefix: right pane overflows the content",
            rightLocation[0] >= contentLocation[0] &&
                rightLocation[0] + right.width <= contentLocation[0] + content.width + 1,
        )
        assertTrue(
            "$prefix: left pane overflows the content",
            leftLocation[0] >= contentLocation[0] &&
                leftLocation[0] + left.width <= contentLocation[0] + content.width + 1,
        )
    }

    private fun forceRelayout() {
        idle()
        val metrics = activity.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, width, height)
        idle()
    }

    private companion object {
        const val SETTINGS = "settings"
        const val CACHE = "scan_cache_v1"
        const val KEY_AUTO_CONNECT = "auto_connect"
        const val SIMPLE_SECRET = "7HQighJPBNMYVRNB6tdkVw"
        const val DD_SECRET = "dd10400103324995b07c030386e886e7f1"
    }
}
