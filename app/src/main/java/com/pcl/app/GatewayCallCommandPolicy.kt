package com.pcl.app

/** Primitive ABI: call states idle/ringing/offhook/unknown/absent; commands unknown/answer/reject/hangup/dial/dial-SIM. */
internal object CallPolicyEngine {
    fun state(s: String?): Int = when(s) {
        LinkService.CALL_IDLE -> 0
        LinkService.CALL_RINGING -> 1
        LinkService.CALL_OFFHOOK -> 2
        null -> 4
        else -> 3
    }
    fun command(s: String?): Int = when(s) {
        "ANSWER" -> 1
        "REJECT" -> 2
        "HANGUP" -> 3
        "DIAL" -> 4
        "DIAL_SIM" -> 5
        else -> 0
    }
    fun decide(op:Int,a:Int,b:Int,flags:Int=0,start:Long=0,now:Long=0,window:Long=0):Boolean? {
        if (!NativeApp.AVAILABLE) return null
        val v=try { NativeApp.callPolicy(op,a,b,flags,start,now,window) }
            catch (_: LinkageError) { -1 }
        return when(v){0->false;1->true;else->null}
    }
}

/** Reject stale Bluetooth call controls instead of acting on an unrelated SIM call. */
internal object GatewayCallCommandPolicy {
    fun allows(command: String, actualState: String): Boolean = CallPolicyEngine.decide(0,CallPolicyEngine.command(command),CallPolicyEngine.state(actualState)) ?: when (command) {
        "ANSWER", "REJECT" -> actualState == LinkService.CALL_RINGING
        "HANGUP" -> actualState == LinkService.CALL_OFFHOOK
        "DIAL", "DIAL_SIM" -> actualState == LinkService.CALL_IDLE
        else -> false
    }
}

/** Correlated ACK + actual connected state are both required to claim Remote ownership. */
internal object RemoteCallOwnershipPolicy {
    fun claims(
        pendingAnswer: Boolean,
        pendingCommand: String?,
        accepted: Boolean,
        state: String,
        dialStartedAtMs: Long,
        nowMs: Long,
        dialWindowMs: Long,
    ): Boolean {
        CallPolicyEngine.decide(1,CallPolicyEngine.command(pendingCommand),CallPolicyEngine.state(state),
            (if(pendingAnswer) 1 else 0) or (if(accepted) 2 else 0),dialStartedAtMs,nowMs,dialWindowMs)?.let { return it }
        if (!accepted || state != LinkService.CALL_OFFHOOK) return false
        if (pendingAnswer && pendingCommand == "ANSWER") return true
        return pendingCommand in setOf("DIAL", "DIAL_SIM") &&
            dialStartedAtMs > 0L && nowMs >= dialStartedAtMs &&
            nowMs - dialStartedAtMs < dialWindowMs
    }
}

/** Aggregate telephony states cannot identify which call to control during call waiting. */
internal object SimCallConcurrencyPolicy {
    fun isWaiting(previous: String, next: String): Boolean =
        CallPolicyEngine.decide(2,CallPolicyEngine.state(previous),CallPolicyEngine.state(next))
            ?: (previous == LinkService.CALL_OFFHOOK && next == LinkService.CALL_RINGING)

    /** Under uncertainty we keep audio on the Gateway and disable remote call control. */
    fun shouldBlock(callWaitingSeen: Boolean, multipleActiveSubscriptions: Boolean): Boolean =
        CallPolicyEngine.decide(3,0,0,(if(callWaitingSeen) 1 else 0) or (if(multipleActiveSubscriptions) 2 else 0))
            ?: (callWaitingSeen || multipleActiveSubscriptions)

    fun shouldRecheck(current: String, observed: String?, waitingSeen: Boolean): Boolean =
        CallPolicyEngine.decide(4,CallPolicyEngine.state(current),CallPolicyEngine.state(observed),if(waitingSeen) 1 else 0)
            ?: (observed != null && current != LinkService.CALL_IDLE &&
            (observed == LinkService.CALL_IDLE ||
                (current == LinkService.CALL_RINGING && observed == LinkService.CALL_OFFHOOK) ||
                (current == LinkService.CALL_OFFHOOK && observed == LinkService.CALL_RINGING && !waitingSeen)))
}
