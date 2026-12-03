package app.mtproxyfinder

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class ProxyTesterTest {

    @Test
    fun reportsProgressAndDropsUnreachableProxies() = runBlocking {
        val server = startServer()
        val deadPort = ServerSocket(0).use { it.localPort }
        val proxies = listOf(
            Proxy("127.0.0.1", server.localPort, SECRET, "test"),
            Proxy("127.0.0.1", deadPort, SECRET, "test"),
        )

        val updates = ProxyTester(samples = 2, timeoutMs = 800).testAll(proxies).toList()
        server.close()

        assertEquals(2, updates.size)
        assertEquals(2, updates.maxOf { it.tested })
        val alive = updates.mapNotNull { it.alive }
        assertEquals(1, alive.size)
        assertEquals(server.localPort, alive.first().port)
        assertTrue((alive.first().tcpMs ?: 0) >= 1)
        assertEquals(2, alive.first().okSamples)
    }

    @Test
    fun computesMedianLatency() {
        val tester = ProxyTester()

        assertEquals(30, tester.medianOf(listOf(20, 30, 40)))
        assertEquals(25, tester.medianOf(listOf(40, 20, 30, 10)))
        assertEquals(7, tester.medianOf(listOf(7)))
    }

    private fun startServer(): ServerSocket {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            while (!server.isClosed) {
                try {
                    server.accept().close()
                } catch (e: Exception) {
                    break
                }
            }
        }
        return server
    }

    private companion object {
        const val SECRET = "dd0123456789abcdef0123456789abcdef"
    }
}
