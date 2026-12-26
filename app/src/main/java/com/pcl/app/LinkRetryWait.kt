package com.pcl.app

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The pause between two connection attempts, which Bluetooth news can cut short. */
internal class LinkRetryWait {
    private val lock = ReentrantLock()
    private val news = lock.newCondition()
    private var waiting = false
    private var woken = false

    /** Waits [ms]; true when [wake] ended it early. A wake with nobody waiting is not remembered. */
    @Throws(InterruptedException::class)
    fun await(ms: Long): Boolean = lock.withLock {
        waiting = true
        woken = false
        try {
            var left = ms * 1_000_000L
            while (!woken && left > 0L) left = news.awaitNanos(left)
            woken
        } finally {
            waiting = false
        }
    }

    fun wake() = lock.withLock {
        if (waiting) {
            woken = true
            news.signalAll()
        }
    }

    companion object {
        /** Bluetooth was switched on, or the selected phone just came into reach. */
        fun shouldRetryNow(bluetoothOn: Boolean, connectedAddress: String?, peerAddress: String?): Boolean =
            bluetoothOn || (connectedAddress != null && peerAddress != null &&
                connectedAddress.equals(peerAddress, ignoreCase = true))
    }
}
