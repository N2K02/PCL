package com.pcl.app
import org.junit.Assert.*
import org.junit.Test
class LiveVoicePolicyTest {
    @Test fun onlySingleEligibleActiveCallCanStream(){
        val a=AdvancedCall(1,1,AdvancedCallPolicy.END)
        assertEquals(1L,LiveVoicePolicy.singleActive(AdvancedSnapshot(1,listOf(a))))
        for(calls in listOf(emptyList(),listOf(a.copy(state=2)),listOf(a.copy(mask=0)),listOf(a,a.copy(id=2,state=3)))){
            assertNull(LiveVoicePolicy.singleActive(AdvancedSnapshot(1,calls)))
        }
        assertFalse(LiveVoicePolicy.matches(AdvancedSnapshot(1,listOf(a)),2))
    }
    @Test fun consentIsCallSpecificAndExpires(){
        assertTrue(LiveVoicePolicy.consentMatches(1,1,100,99))
        assertFalse(LiveVoicePolicy.consentMatches(1,1,100,100))
        assertFalse(LiveVoicePolicy.consentMatches(2,1,100,99))
        assertFalse(LiveVoicePolicy.consentMatches(0,0,100,99))
    }
    @Test fun consentAndActiveSessionRequireExactSnapshotRevision(){
        val snap=AdvancedSnapshot(10,listOf(AdvancedCall(1,1,AdvancedCallPolicy.END)))
        assertTrue(LiveVoicePolicy.matches(snap,1,10))
        assertFalse(LiveVoicePolicy.matches(snap.copy(revision=11),1,10))
        assertFalse(LiveVoicePolicy.matches(snap,1,0))
        assertTrue(LiveVoicePolicy.consentMatches(1,10,1,10,100,99))
        assertFalse(LiveVoicePolicy.consentMatches(1,11,1,10,100,99))
        assertFalse(LiveVoicePolicy.consentMatches(1,10,1,10,100,100))
    }
    @Test fun nativeGraphRejectsUnknownExtraCallsAndConferences(){
        if(System.getProperty("n2k02.native.required")=="true")assertTrue(NativeApp.AVAILABLE)
        for(state in 0..5)for(count in 0..9)for(eligible in listOf(false,true))for(topology in listOf(false,true)){
            assertEquals(NativeApp.AVAILABLE&&state==1&&count==1&&eligible&&topology,
                LiveVoicePolicy.graphEligible(state,count,eligible,topology))
        }
    }
    @Test fun liveCommandsAreRoleRestricted(){
        assertTrue("VOICE_OFFER" in Commands.GATEWAY_HANDLES)
        assertFalse("VOICE_OFFER" in Commands.REMOTE_HANDLES)
        assertTrue("VOICE_ACTIVE" in Commands.REMOTE_HANDLES)
        assertFalse("VOICE_ACTIVE" in Commands.GATEWAY_HANDLES)
    }
}
