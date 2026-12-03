package app.mtproxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Coverage must eventually reach every stale entry, exactly once per stale cycle. */
class RevalidationQueueTest {

    private fun proxy(server: String, measuredAt: Long = 0L) = Proxy(
        server = server,
        port = 443,
        secret = "dd0123456789abcdef0123456789abcdef",
        source = "cache",
        latencyMs = 200,
        transport = "secure",
        probeOkSamples = 2,
        probeAttempts = 2,
        measuredAt = measuredAt,
    )

    @Test
    fun drainsEveryStaleProxyInBoundedRounds() {
        val queue = RevalidationQueue(batchSize = 3)
        queue.enqueue((1..10).map { proxy("p$it.example.com") })

        val rounds = mutableListOf<Int>()
        while (!queue.isIdle()) {
            val batch = queue.nextBatch()
            rounds += batch.size
            queue.complete(batch, batch, removedCount = 0)
        }

        assertEquals(listOf(3, 3, 3, 1), rounds)
        assertEquals(10, queue.total)
        assertEquals(10, queue.checked)
        assertEquals(0, queue.pending)
        assertEquals(0, queue.removed)
    }

    @Test
    fun theSameStaleProxyIsNeverQueuedOrCheckedTwice() {
        val queue = RevalidationQueue(batchSize = 2)
        val stale = listOf(proxy("a.example.com"), proxy("b.example.com"))

        assertEquals(2, queue.enqueue(stale))
        assertEquals("re-enqueuing the same entries must add nothing", 0, queue.enqueue(stale))

        val first = queue.nextBatch()
        assertEquals(2, first.size)
        queue.complete(first, emptyList(), removedCount = 0)

        assertEquals("a failed entry is not retried in the same cycle", 0, queue.enqueue(stale))
        assertEquals(0, queue.pending)
        assertEquals(2, queue.checked)
    }

    @Test
    fun anAllDeadBatchIsCountedAsRemovedAndLeavesTheQueueEmpty() {
        val queue = RevalidationQueue(batchSize = 4)
        queue.enqueue((1..4).map { proxy("dead$it.example.com") })

        val batch = queue.nextBatch()
        queue.complete(batch, refreshed = emptyList(), removedCount = batch.size)

        assertEquals(4, queue.total)
        assertEquals(4, queue.checked)
        assertEquals(4, queue.removed)
        assertTrue(queue.isIdle())
        assertEquals(0, queue.pending)
    }

    @Test
    fun aRevalidatedProxyCanBeQueuedAgainAfterANewStaleCycle() {
        val queue = RevalidationQueue(batchSize = 2)
        val entry = proxy("cycling.example.com")
        queue.enqueue(listOf(entry))
        val batch = queue.nextBatch()
        queue.complete(batch, refreshed = listOf(entry.copy(measuredAt = 5_000L)), removedCount = 0)

        assertEquals("a fresh measurement opens a new stale cycle", 1, queue.enqueue(listOf(entry)))
        assertEquals(2, queue.total)
        assertEquals(1, queue.checked)
    }

    @Test
    fun resetClearsCoverageState() {
        val queue = RevalidationQueue(batchSize = 2)
        queue.enqueue(listOf(proxy("a.example.com"), proxy("b.example.com")))

        queue.reset()

        assertTrue(queue.isIdle())
        assertEquals(0, queue.total)
        assertEquals(0, queue.checked)
        assertEquals(0, queue.removed)
        assertFalse("after a reset the same entry can be queued again", queue.enqueue(listOf(proxy("a.example.com"))) == 0)
    }
}
