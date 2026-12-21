package app.mtproxyfinder

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A proxy pasted by hand goes through the same TCP and MTProto checks as a scan:
 * a verified one joins the list and the cache, a dead or malformed one does not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScanViewModelManualTest {

    private lateinit var app: Application

    private val manualLink =
        "tg://proxy?server=manual.example.com&port=443&secret=dd0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("scan_cache_v1", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun deps(
        alive: Boolean = true,
        revalidate: suspend (List<Proxy>) -> List<Proxy> = { emptyList() },
    ) = ScanDependencies(
        fetch = { error("a manual check must not fetch the feeds") },
        testProxies = { list ->
            flowOf(ProxyTester.Update(tested = 1, total = 1, alive = if (alive) list.first() else null))
        },
        verifyProxies = { list ->
            flowOf(
                MtProtoProber.Update(
                    tested = 1,
                    total = 1,
                    verified = list.first().copy(
                        latencyMs = 180,
                        transport = "secure",
                        probeOkSamples = 2,
                        probeAttempts = 2,
                        measuredAt = 9_000L,
                    ),
                ),
            )
        },
        revalidate = revalidate,
        now = { 10_000L },
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitManual(vm: ScanViewModel): ScanViewModel.ManualCheck {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val manual = vm.state.value.manual
            if (manual != null && manual.phase != ScanViewModel.ManualCheck.Phase.CHECKING) return manual
            Thread.sleep(10)
        }
        error("manual check did not finish: ${vm.state.value.manual}")
    }

    @Test
    fun aVerifiedLinkIsAddedRankedAndCached() {
        val vm = ScanViewModel(app, deps())

        vm.checkManualProxy(manualLink)
        val manual = awaitManual(vm)

        assertEquals(ScanViewModel.ManualCheck.Phase.VERIFIED, manual.phase)
        assertEquals("manual.example.com", manual.server)
        assertEquals(180, manual.latencyMs)
        val verified = vm.state.value.verified.single()
        assertEquals("manual.example.com", verified.server)
        assertEquals(ScanViewModel.MANUAL_SOURCE, verified.source)
        assertEquals(9_000L, verified.measuredAt)
        val cached = ProxyCache.load(app)?.proxies?.single()
        assertNotNull("the manual proxy must be in the cache", cached)
        assertEquals("manual.example.com", cached?.server)

        vm.manualHandled()
        assertNull(vm.state.value.manual)
    }

    @Test
    fun aRawServerPortSecretLineIsAcceptedToo() {
        val vm = ScanViewModel(app, deps())

        vm.checkManualProxy("raw.example.com:443:dd0123456789abcdef0123456789abcdef")
        val manual = awaitManual(vm)

        assertEquals(ScanViewModel.ManualCheck.Phase.VERIFIED, manual.phase)
        assertEquals("raw.example.com", vm.state.value.verified.single().server)
    }

    @Test
    fun malformedInputIsRejectedWithoutTouchingTheList() {
        val vm = ScanViewModel(app, deps())

        vm.checkManualProxy("this is not a proxy link")
        idle()

        assertEquals(ScanViewModel.ManualCheck.Phase.INVALID, vm.state.value.manual?.phase)
        assertTrue(vm.state.value.verified.isEmpty())
        assertNull(ProxyCache.load(app))
    }

    @Test
    fun aProxyThatFailsTheMtProtoProbeIsNotAdded() {
        val vm = ScanViewModel(app, deps(alive = false))

        vm.checkManualProxy(manualLink)
        val manual = awaitManual(vm)

        assertEquals(ScanViewModel.ManualCheck.Phase.REJECTED, manual.phase)
        assertEquals("manual.example.com", manual.server)
        assertTrue(vm.state.value.verified.isEmpty())
        assertNull(ProxyCache.load(app))
    }

    @Test
    fun anExistingEndpointKeepsItsFeedsAndGetsTheFreshMeasurement() {
        ProxyCache.save(
            app,
            listOf(
                Proxy(
                    server = "manual.example.com",
                    port = 443,
                    secret = "dd0123456789abcdef0123456789abcdef",
                    source = "GitHub SoliSpirit",
                    sources = listOf("GitHub SoliSpirit", "t.me/ProxyMTProto"),
                    latencyMs = 900,
                    transport = "secure",
                    probeOkSamples = 1,
                    probeAttempts = 2,
                    measuredAt = 1_000L,
                ),
            ),
            scanned = 10,
            okSources = 2,
            totalSources = 3,
        )
        val vm = ScanViewModel(app, deps(revalidate = { awaitCancellationNever() }))

        vm.checkManualProxy(manualLink)
        val manual = awaitManual(vm)

        assertEquals(ScanViewModel.ManualCheck.Phase.VERIFIED, manual.phase)
        val merged = vm.state.value.verified.single()
        assertEquals(180, merged.latencyMs)
        assertEquals(9_000L, merged.measuredAt)
        assertEquals("GitHub SoliSpirit", merged.source)
        assertEquals(listOf("GitHub SoliSpirit", "t.me/ProxyMTProto"), merged.sources)
    }

    private suspend fun awaitCancellationNever(): List<Proxy> {
        kotlinx.coroutines.awaitCancellation()
    }
}
