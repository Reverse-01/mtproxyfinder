package app.mtproxyfinder

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A favorite must survive a restart, which means it is read from storage again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FavoriteStoreTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(FavoriteStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun togglingAddsThenRemovesAndPersistsAcrossInstances() {
        val store = FavoriteStore(app)
        assertTrue(store.load().isEmpty())

        assertEquals(setOf("a:443:secret"), store.toggle("a:443:secret"))
        assertEquals(setOf("a:443:secret", "b:443:secret"), store.toggle("b:443:secret"))
        assertEquals(setOf("a:443:secret"), store.toggle("b:443:secret"))

        assertEquals(
            "a fresh store must see the same favorites",
            setOf("a:443:secret"),
            FavoriteStore(app).load(),
        )
    }

    @Test
    fun twoStoresShareTheSamePersistedSet() {
        FavoriteStore(app).toggle("first:443:secret")
        FavoriteStore(app).toggle("second:443:secret")

        assertEquals(
            setOf("first:443:secret", "second:443:secret"),
            FavoriteStore(app).load(),
        )
    }

    @Test
    fun clearRemovesEveryFavorite() {
        val store = FavoriteStore(app)
        store.toggle("a:443:secret")

        store.clear()

        assertTrue(FavoriteStore(app).load().isEmpty())
    }
}
