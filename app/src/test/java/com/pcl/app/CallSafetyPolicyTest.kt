package com.pcl.app

import org.junit.Assert.*
import org.junit.Test

class CallSafetyPolicyTest {
    @Test fun installationRequiresProvenIdleTelecomAndNoLocalOrLinkedCall(){
        for(link in listOf(false,true))for(local in listOf(false,true))for(busy in listOf(null,false,true))
            assertEquals(!link&&!local&&busy==false,CallSafetyPolicy.mayInstall(link,local,busy))
        assertFalse(LiveVoicePolicy.LIVE_CALL_AUDIO_VERIFIED)
    }
    @Test fun swapRequiresBothCallStatesToChange(){
        val before=mapOf(1L to 1,2L to 2)
        val after=mapOf(1L to 2,2L to 1)
        assertTrue(CallSafetyPolicy.swapConfirmed(1,before,after,emptySet()))
        assertTrue(CallSafetyPolicy.swapConfirmed(2,before,after,emptySet()))
        assertFalse(CallSafetyPolicy.swapConfirmed(1,before,before,emptySet()))
        assertFalse(CallSafetyPolicy.swapConfirmed(1,before,mapOf(1L to 2,2L to 2),emptySet()))
    }
    @Test fun alreadyExistingConferenceIsNotConfirmation(){
        val old=setOf(setOf(1L,2L))
        assertFalse(CallSafetyPolicy.conferenceConfirmed(1,old,old))
        assertTrue(CallSafetyPolicy.conferenceConfirmed(1,emptySet(),old))
        assertFalse(CallSafetyPolicy.conferenceConfirmed(3,emptySet(),old))
        assertTrue(CallSafetyPolicy.conferenceConfirmed(1,old,setOf(setOf(1L,2L,3L))))
    }
}
