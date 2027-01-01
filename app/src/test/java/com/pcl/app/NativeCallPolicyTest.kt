package com.pcl.app
import org.junit.Assert.*
import org.junit.Test

class NativeCallPolicyTest {
    @Test fun exhaustiveParity() {
        val states=listOf(LinkService.CALL_IDLE,LinkService.CALL_RINGING,LinkService.CALL_OFFHOOK,"unknown")
        val commands=listOf("UNKNOWN","ANSWER","REJECT","HANGUP","DIAL","DIAL_SIM")
        if(System.getProperty("n2k02.native.required")=="true") assertTrue(NativeApp.AVAILABLE)
        for(cmd in commands) for(s in states) {
            val expected=when(cmd) {
                "ANSWER","REJECT" -> s==states[1]
                "HANGUP" -> s==states[2]
                "DIAL","DIAL_SIM" -> s==states[0]
                else -> false
            }
            assertEquals(expected,GatewayCallCommandPolicy.allows(cmd,s))
            if(NativeApp.AVAILABLE) assertEquals(expected,CallPolicyEngine.decide(0,CallPolicyEngine.command(cmd),CallPolicyEngine.state(s)))
            for(pending in listOf(false,true)) for(ack in listOf(false,true)) {
                for((start,now,window) in listOf(Triple(0L,1L,10L),Triple(1L,0L,10L),Triple(1L,11L,10L),Triple(1L,10L,10L),Triple(1L,Long.MAX_VALUE,Long.MAX_VALUE))) {
                    val owns=ack&&s==states[2]&&(pending&&cmd=="ANSWER"||(cmd=="DIAL"||cmd=="DIAL_SIM")&&start>0&&now>=start&&now-start<window)
                    assertEquals(owns,RemoteCallOwnershipPolicy.claims(pending,cmd,ack,s,start,now,window))
                    if(NativeApp.AVAILABLE) assertEquals(owns,CallPolicyEngine.decide(1,CallPolicyEngine.command(cmd),CallPolicyEngine.state(s),(if(pending)1 else 0) or (if(ack)2 else 0),start,now,window))
                }
            }
        }
        for(current in states) for(observed in states+listOf(null)) for(waiting in listOf(false,true)) {
            val expected=observed!=null&&current!=states[0]&&(observed==states[0]||current==states[1]&&observed==states[2]||current==states[2]&&observed==states[1]&&!waiting)
            assertEquals(expected,SimCallConcurrencyPolicy.shouldRecheck(current,observed,waiting))
            if(NativeApp.AVAILABLE) assertEquals(expected,CallPolicyEngine.decide(4,CallPolicyEngine.state(current),CallPolicyEngine.state(observed),if(waiting)1 else 0))
            if(observed!=null)assertEquals(current==states[2]&&observed==states[1],SimCallConcurrencyPolicy.isWaiting(current,observed))
        }
        for(waiting in listOf(false,true)) for(multi in listOf(false,true)) assertEquals(waiting||multi,SimCallConcurrencyPolicy.shouldBlock(waiting,multi))
        if(NativeApp.AVAILABLE)assertEquals(-1,NativeApp.callPolicy(99,0,0,0,0,0,0))
    }
}
