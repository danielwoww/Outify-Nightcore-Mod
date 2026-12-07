package cc.tomko.outify.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class OutputGateTest {
    @Test
    fun openGateDoesNotWait() {
        val gate = OutputGate({ true })
        val start = System.nanoTime()
        assertTrue(gate.await(5_000))
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1))
    }

    @Test
    fun closedGateWaitsForTheTimeoutThenReportsClosed() {
        val gate = OutputGate({ false })
        val start = System.nanoTime()
        assertFalse(gate.await(150))
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(140))
    }

    @Test
    fun signalWakesAWaiterAsSoonAsTheGateOpens() {
        val open = AtomicBoolean(false)
        val gate = OutputGate(open::get)
        val waiting = CountDownLatch(1)
        var result = false
        val waiter = Thread {
            waiting.countDown()
            result = gate.await(10_000)
        }
        val start = System.nanoTime()
        waiter.start()
        waiting.await()
        Thread.sleep(50)
        open.set(true)
        gate.signal()
        waiter.join(5_000)
        assertFalse(waiter.isAlive)
        assertTrue(result)
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
    }
}
