package app.mtproxyfinder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * Measures connection setup time to every proxy in parallel.
 *
 * A proxy counts as alive only if at least two of [samples] TCP connects succeed;
 * its score is the median connect time, so a single lucky handshake cannot win.
 */
class ProxyTester(
    private val samples: Int = 3,
    private val timeoutMs: Int = 2_500,
    private val concurrency: Int = 40,
) {
    data class Update(val tested: Int, val total: Int, val alive: Proxy?)

    fun testAll(proxies: List<Proxy>): Flow<Update> = channelFlow {
        val gate = Semaphore(concurrency)
        val done = AtomicInteger(0)
        coroutineScope {
            proxies.forEach { proxy ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        val alive = measure(proxy)
                        emitProgress(done.incrementAndGet(), proxies.size, alive)
                    }
                }
            }
        }
    }

    private suspend fun ProducerScope<Update>.emitProgress(tested: Int, total: Int, alive: Proxy?) {
        send(Update(tested = tested, total = total, alive = alive))
    }

    private fun measure(proxy: Proxy): Proxy? {
        val times = ArrayList<Int>(samples)
        repeat(samples) {
            connectOnce(proxy)?.let(times::add)
        }
        if (times.size < minOf(2, samples)) return null
        return proxy.copy(tcpMs = medianOf(times), okSamples = times.size, tcpSamples = samples)
    }

    private fun connectOnce(proxy: Proxy): Int? {
        val socket = Socket()
        return try {
            val started = System.nanoTime()
            socket.connect(InetSocketAddress(proxy.server, proxy.port), timeoutMs)
            val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).toInt()
            elapsedMs.coerceAtLeast(1)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }

    internal fun medianOf(values: List<Int>): Int {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
    }
}
