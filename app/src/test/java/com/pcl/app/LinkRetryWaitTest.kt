package com.pcl.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class LinkRetryWaitTest {
    @Test fun bluetoothNewsEndsTheWaitEarly() {
        val wait = LinkRetryWait()
        var early = false
        val started = System.nanoTime()
        val waiter = thread { early = wait.await(20_000L) }
        while (waiter.isAlive && System.nanoTime() - started < 10_000_000_000L) { wait.wake(); Thread.sleep(5) }
        waiter.join(1_000L)
        assertFalse(waiter.isAlive)
        assertTrue(early)
    }

    @Test fun anOldWakeDoesNotSkipTheNextBackoff() {
        val wait = LinkRetryWait()
        wait.wake()
        val started = System.nanoTime()
        assertFalse(wait.await(60L))
        assertTrue(System.nanoTime() - started >= 55_000_000L)
    }

    @Test fun stoppingTheLinkStillInterruptsTheWait() {
        val wait = LinkRetryWait()
        var interrupted = false
        val waiter = thread {
            try { wait.await(20_000L) } catch (_: InterruptedException) { interrupted = true }
        }
        Thread.sleep(50)
        waiter.interrupt()
        waiter.join(2_000L)
        assertTrue(interrupted)
    }

    @Test fun onlyTheSelectedPhoneOrBluetoothItselfTriggersARetry() {
        assertTrue(LinkRetryWait.shouldRetryNow(true, null, null))
        assertTrue(LinkRetryWait.shouldRetryNow(false, "AA:BB", "aa:bb"))
        assertFalse(LinkRetryWait.shouldRetryNow(false, "AA:BB", "CC:DD"))
        assertFalse(LinkRetryWait.shouldRetryNow(false, null, "CC:DD"))
        assertFalse(LinkRetryWait.shouldRetryNow(false, "AA:BB", null))
    }
}
