package com.pcl.app

/** Bluetooth disconnect invalidates an unfinished call's timeline. On
 * reconnect the Gateway sends a snapshot: if that call is already active,
 * ignore every event belonging to it until a confirmed IDLE state. */
internal class SimCallRecoveryGuard(private val nativeEnabled: Boolean = true) {
    private var awaitingIdle = false

    fun onDisconnect() { awaitingIdle = true }

    fun shouldTrack(state: String): Boolean {
        if (nativeEnabled && NativeApp.AVAILABLE) {
            val result = try { NativeApp.recoveryState(if (awaitingIdle) 1 else 0,
                if (state == LinkService.CALL_IDLE) 1 else 0) } catch (_: LinkageError) { -1 }
            when (result) {
                0 -> { awaitingIdle = false; return false }
                1 -> return true
                2 -> return false
            }
        }
        if (!awaitingIdle) return true
        if (state == LinkService.CALL_IDLE) awaitingIdle = false
        return false
    }

    val suppressing: Boolean get() = awaitingIdle
}
