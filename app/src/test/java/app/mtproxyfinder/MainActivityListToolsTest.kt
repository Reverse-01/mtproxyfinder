package app.mtproxyfinder

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.chip.Chip
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The search box, the transport/favorite chips, the favorite stars and the
 * manual proxy dialog are wired to the real activity and act on the list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class MainActivityListToolsTest {

    private lateinit var app: Application
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    private val now = System.currentTimeMillis()

    private val tls = Proxy(
        "fast.example.com", 443, SIMPLE_SECRET, "feed-a",
        sources = listOf("feed-a"), latencyMs = 150, transport = "fakeTLS",
        probeOkSamples = 2, probeAttempts = 2, measuredAt = now,
    )
    private val secure = Proxy(
        "secure.example.com", 8443, DD_SECRET, "feed-b",
        sources = listOf("feed-b"), latencyMs = 220, transport = "secure",
        probeOkSamples = 2, probeAttempts = 2, measuredAt = now,
    )
    private val classic = Proxy(
        "classic.example.com", 443, SIMPLE_SECRET, "feed-c",
        sources = listOf("feed-c"), latencyMs = 300, transport = "obfuscated2",
        probeOkSamples = 2, probeAttempts = 2, measuredAt = now,
    )

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs("settings").edit().clear().commit()
        prefs("scan_cache_v1").edit().clear().commit()
        prefs(FavoriteStore.PREFS).edit().clear().commit()
        AppDependencies.update = UpdateDependencies(
            currentVersion = "3.14",
            check = { UpdateCheck.UpToDate },
            download = { _, _, _ -> error("no update download expected") },
        )
    }

    @After
    fun tearDown() {
        if (this::controller.isInitialized) {
            runCatching { controller.pause().stop().destroy() }
        }
        if (this::activity.isInitialized) {
            runCatching { activity.viewModelStore.clear() }
        }
        AppDependencies.scan = ScanDependencies()
        AppDependencies.update = UpdateDependencies()
    }

    @Test
    fun searchTransportFilterAndFavoritesNarrowTheListAndSurviveRecreation() {
        ProxyCache.save(
            app,
            listOf(tls, secure, classic),
            scanned = 30,
            okSources = 3,
            totalSources = 4,
        )
        installDeps()
        launch()
        awaitItemCount(3)

        val search = activity.findViewById<EditText>(R.id.search_input)
        assertEquals("3", activity.findViewById<TextView>(R.id.list_count).text.toString())

        search.setText("secure")
        awaitItemCount(1)
        assertEquals("secure.example.com", firstServer())
        assertEquals("1/3", activity.findViewById<TextView>(R.id.list_count).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.filter_empty).visibility)

        search.setText("")
        awaitItemCount(3)

        activity.findViewById<Chip>(R.id.filter_tls).performClick()
        idle()
        awaitItemCount(1)
        assertEquals("fast.example.com", firstServer())

        activity.findViewById<Chip>(R.id.filter_favorites).performClick()
        idle()
        awaitItemCount(0)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.filter_empty).visibility)

        activity.findViewById<Chip>(R.id.filter_all).performClick()
        idle()
        awaitItemCount(3)

        // Star the best proxy from its card, then narrow to favorites.
        activity.findViewById<View>(R.id.best_favorite).performClick()
        idle()
        assertTrue(FavoriteStore(app).load().contains(tls.key))

        activity.findViewById<Chip>(R.id.filter_favorites).performClick()
        idle()
        awaitItemCount(1)
        assertEquals("fast.example.com", firstServer())
        assertEquals("1/3", activity.findViewById<TextView>(R.id.list_count).text.toString())

        // Recreate the screen: the filter, the count and the star come back.
        controller.recreate()
        idle()
        activity = controller.get()
        idle()
        awaitItemCount(1)
        assertEquals("fast.example.com", firstServer())
        assertTrue(FavoriteStore(activity).load().contains(tls.key))
    }

    @Test
    fun manualProxyDialogRunsTheRealChecksAndAddsTheProxy() {
        installDeps(
            tester = { list -> flowOf(ProxyTester.Update(1, list.size, list.first())) },
            prober = { list ->
                flowOf(
                    MtProtoProber.Update(
                        tested = 1,
                        total = 1,
                        verified = list.first().copy(
                            latencyMs = 190,
                            transport = "secure",
                            probeOkSamples = 2,
                            probeAttempts = 2,
                            measuredAt = System.currentTimeMillis(),
                        ),
                    ),
                )
            },
        )
        launch()

        activity.findViewById<View>(R.id.manual_button).performClick()
        idle()

        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
        assertNotNull("the manual proxy dialog must open", dialog)
        val input = requireNotNull(findEditText(dialog!!.window!!.decorView)) {
            "the dialog must hold a text field"
        }
        input.setText("tg://proxy?server=manual.example.com&port=443&secret=dd0123456789abcdef0123456789abcdef")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()

        awaitItemCount(1)
        assertEquals("manual.example.com", firstServer())
        assertEquals(
            "manual.example.com",
            ProxyCache.load(app)?.proxies?.single()?.server,
        )
    }

    private fun installDeps(
        tester: (List<Proxy>) -> Flow<ProxyTester.Update> = { kotlinx.coroutines.flow.emptyFlow() },
        prober: (List<Proxy>) -> Flow<MtProtoProber.Update> = { kotlinx.coroutines.flow.emptyFlow() },
    ) {
        AppDependencies.scan = ScanDependencies(
            fetch = { awaitCancellation() },
            testProxies = tester,
            verifyProxies = prober,
            revalidate = { awaitCancellation() },
            now = { System.currentTimeMillis() },
        )
    }

    private fun launch() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun list(): RecyclerView = activity.findViewById(R.id.proxy_list)

    private fun firstServer(): String {
        val adapter = list().adapter as ListAdapter<Proxy, *>
        return (adapter.currentList.first() as Proxy).server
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

    private fun findEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findEditText(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)

    private companion object {
        const val SIMPLE_SECRET = "7HQighJPBNMYVRNB6tdkVw"
        const val DD_SECRET = "dd10400103324995b07c030386e886e7f1"
    }
}
