package app.mtproxyfinder

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CachedScan(
    val proxies: List<Proxy>,
    val savedAt: Long,
    val scanned: Int,
    val okSources: Int,
    val totalSources: Int,
)

/**
 * Keeps the last verified proxy list so the app opens with something useful
 * instead of an empty screen, and so a failed refresh does not lose results.
 * Only proxies that already passed the MTProto probe are ever stored.
 */
object ProxyCache {

    private const val PREFS = "scan_cache_v1"
    private const val KEY_LAST_SCAN = "last_scan"

    // A live scan can verify well over a hundred proxies. The old cap of 60 made
    // half of them vanish after a restart with no indication; this ceiling only
    // guards against a malicious feed flooding preferences.
    private const val MAX_PROXIES = 400

    fun load(context: Context): CachedScan? {
        val raw = prefs(context).getString(KEY_LAST_SCAN, null) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val array = root.optJSONArray("proxies") ?: JSONArray()
            val proxies = buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val proxy = ProxyParser.build(
                        server = item.optString("server", ""),
                        port = item.optInt("port", -1),
                        secret = item.optString("secret", ""),
                        source = item.optString("source", ""),
                    ) ?: continue
                    add(
                        proxy.copy(
                            latencyMs = item.optInt("latencyMs", 0).takeIf { it > 0 },
                            tcpMs = item.optInt("tcpMs", 0).takeIf { it > 0 },
                            okSamples = item.optInt("okSamples", 0),
                            tcpSamples = item.optInt("tcpSamples", 0),
                            transport = item.optString("transport", "").takeIf { it.isNotBlank() },
                            probeOkSamples = item.optInt("probeOkSamples", 0),
                            probeAttempts = item.optInt("probeAttempts", 0),
                            // Old caches have no timestamp: 0 marks them stale.
                            measuredAt = item.optLong("measuredAt", 0L),
                            // Pre-2.2 caches stored a single source name.
                            sources = item.optJSONArray("sources").toStringList()
                                .ifEmpty { listOf(item.optString("source", "")) },
                        ),
                    )
                }
            }
            if (proxies.isEmpty()) return null
            CachedScan(
                proxies = ProxyRanking.ranked(proxies),
                savedAt = root.optLong("savedAt", 0L),
                scanned = root.optInt("scanned", 0),
                okSources = root.optInt("okSources", 0),
                totalSources = root.optInt("totalSources", 0),
            )
        }.getOrNull()
    }

    fun save(
        context: Context,
        proxies: List<Proxy>,
        scanned: Int,
        okSources: Int,
        totalSources: Int,
    ) {
        val root = JSONObject().apply {
            put("savedAt", System.currentTimeMillis())
            put("scanned", scanned)
            put("okSources", okSources)
            put("totalSources", totalSources)
            put(
                "proxies",
                JSONArray().apply {
                    proxies.take(MAX_PROXIES).forEach { proxy ->
                        put(
                            JSONObject().apply {
                                put("server", proxy.server)
                                put("port", proxy.port)
                                put("secret", proxy.secret)
                                put("source", proxy.source)
                                put("sources", JSONArray().apply { proxy.sources.forEach { put(it) } })
                                proxy.latencyMs?.let { put("latencyMs", it) }
                                proxy.tcpMs?.let { put("tcpMs", it) }
                                put("okSamples", proxy.okSamples)
                                put("tcpSamples", proxy.tcpSamples)
                                proxy.transport?.let { put("transport", it) }
                                put("probeOkSamples", proxy.probeOkSamples)
                                put("probeAttempts", proxy.probeAttempts)
                                put("measuredAt", proxy.measuredAt)
                            },
                        )
                    }
                },
            )
        }
        prefs(context).edit().putString(KEY_LAST_SCAN, root.toString()).apply()
    }

    /** Reads a JSON string array, skipping missing or blank entries. */
    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                optString(index, "").takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_LAST_SCAN).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
