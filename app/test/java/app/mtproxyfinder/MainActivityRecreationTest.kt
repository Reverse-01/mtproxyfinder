package app.mtproxyfinder

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Kept in its own class so the retained ViewModel from recreate() is sandboxed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainActivityRecreationTest {

    private lateinit var app: Application
    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var activity: MainActivity

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("scan_cache_v1", Context.MODE_PRIVATE).edit().clear().commit()

        ProxyCache.save(
            app,
            listOf(
                Proxy(
                    "cached.example.com",
                    443,
                    SECRET,
                    "cache",
                    latencyMs = 190,
                    transport = "secure",
                    probeOkSamples = 2,
                    probeAttempts = 2,
                    measuredAt = System.currentTimeMillis(),
                ),
            ),
            scanned = 40,
            okSources = 6,
            totalSources = 8,
        )
        AppDependencies.scan = ScanDependencies(
            fetch = { awaitCancellation() },
            testProxies = { emptyFlow() },
            verifyProxies = { emptyFlow() },
            revalidate = { awaitCancellation() },
        )
        AppDependencies.update = UpdateDependencies(
            currentVersion = "2.3",
            check = { UpdateCheck.UpToDate },
            download = { _, _, _ -> error("no update download expected") },
        )
    }

    @After
    fun tearDown() {
        if (this::controller.isInitialized) {
            runCatching { controller.pause().stop().destroy() }
            runCatching { controller.get().viewModelStore.clear() }
        }
        AppDependencies.scan = ScanDependencies()
        AppDependencies.update = UpdateDependencies()
    }

    @Test
    fun keepsSwitchAndCachedResultsAcrossRecreation() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        activity = controller.get()
        idle()

        awaitItemCount(1)
        val vmBefore = ViewModelProvider(activity)[ScanViewModel::class.java]
        assertEquals(1, vmBefore.state.value.verified.size)
        val autoSwitch = activity.findViewById<MaterialSwitch>(R.id.auto_switch)
        assertTrue(autoSwitch.isChecked)
        autoSwitch.performClick()
        idle()
        assertFalse(autoSwitch.isChecked)

        controller.recreate()
        idle()
        activity = controller.get()
        idle()

        assertFalse(activity.findViewById<MaterialSwitch>(R.id.auto_switch).isChecked)
        awaitItemCount(1)
        val vmAfter = ViewModelProvider(activity)[ScanViewModel::class.java]
        assertEquals(1, vmAfter.state.value.verified.size)
        assertEquals(
            activity.getString(
                R.string.status_cached_refreshing,
                activity.getString(R.string.time_now),
            ),
            activity.findViewById<android.widget.TextView>(R.id.status).text.toString(),
        )
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitItemCount(expected: Int) {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            val adapter = activity.findViewById<RecyclerView>(R.id.proxy_list).adapter
            if (adapter?.itemCount == expected) return
            Thread.sleep(10)
        }
        assertEquals(expected, activity.findViewById<RecyclerView>(R.id.proxy_list).adapter?.itemCount)
    }

    private companion object {
        const val SECRET = "7HQighJPBNMYVRNB6tdkVw"
    }
}
