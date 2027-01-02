package com.pcl.app

/** Bounds local alerting without changing the Gateway's call state or history.
 * A peer without call-state refresh cannot prove liveness, so its alert fails closed
 * after three seconds instead of potentially ringing on a dead Bluetooth session.
 */
internal class RemoteRingDeadline(startedAt: Long, val refreshSupported: Boolean, private val nativeEnabled: Boolean = true) {
    private val maxUntil = startedAt + MAX_RING_MS
    private var confirmedUntil = startedAt + STATE_TIMEOUT_MS

    var lastUsedNative = false
        private set

    private fun native(op: Int, now: Long, response: Long = 0, pending: Long = 0): Long? {
        lastUsedNative = false
        if (!nativeEnabled || !NativeApp.AVAILABLE) return null
        val result = try { NativeApp.ringState(op, confirmedUntil, maxUntil, now,
            if (refreshSupported) 1 else 0, response, pending) } catch (_: LinkageError) { Long.MIN_VALUE }
        if (result == Long.MIN_VALUE) return null
        lastUsedNative = true
        return result
    }

    fun confirm(now: Long) {
        native(0, now)?.let {
            if (it >= 0L) confirmedUntil = it
            return
        }
        if (!expired(now) && refreshSupported) {
            confirmedUntil = minOf(now + STATE_TIMEOUT_MS, maxUntil)
        }
    }

    /** Reject delayed, duplicated, or unrelated heartbeat acknowledgements. */
    fun confirmQuery(responseId: Long?, pendingId: Long, now: Long): Boolean {
        native(1, now, responseId ?: 0L, pendingId)?.let {
            if (it < 0L) return false
            confirmedUntil = it
            return true
        }
        if (!refreshSupported || responseId == null || responseId <= 0L ||
            responseId != pendingId || expired(now)) return false
        confirm(now)
        return true
    }

    fun expired(now: Long): Boolean = native(2, now)?.let { it == 1L } ?: (now >= confirmedUntil)

    fun nextCheckIn(now: Long): Long =
        native(3, now) ?: minOf(confirmedUntil - now, QUERY_INTERVAL_MS)
            .coerceAtLeast(0L)

    companion object {
        const val MAX_RING_MS = 90_000L
        private const val STATE_TIMEOUT_MS = 3_000L
        private const val QUERY_INTERVAL_MS = 1_000L
    }
}
