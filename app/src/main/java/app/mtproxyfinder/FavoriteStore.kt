package app.mtproxyfinder

import android.content.Context

/**
 * Remembers the endpoints the user starred. A favorite is stored by [Proxy.key]
 * (server, port and secret), so the mark survives a new scan, a restart and an
 * app upgrade even when the proxy's latency or listed feeds change.
 */
class FavoriteStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): Set<String> = prefs.getStringSet(KEY_KEYS, null)?.toSet().orEmpty()

    /** Adds or removes [key] and returns the full set after the change. */
    fun toggle(key: String): Set<String> {
        val current = load().toMutableSet()
        if (!current.add(key)) current.remove(key)
        prefs.edit().putStringSet(KEY_KEYS, current).apply()
        return current
    }

    fun clear() {
        prefs.edit().remove(KEY_KEYS).apply()
    }

    companion object {
        const val PREFS = "favorites_v1"
        private const val KEY_KEYS = "keys"
    }
}
