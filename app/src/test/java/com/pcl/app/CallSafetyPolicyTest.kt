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
        assertTrue(CallSafetyPolicy.swapConfirmed(1,before,after,emptyMap()))
        assertTrue(CallSafetyPolicy.swapConfirmed(2,before,after,emptyMap()))
        assertTrue(CallSafetyPolicy.swapConfirmed(9,before,after,mapOf(9L to setOf(1L,2L))))
        assertFalse(CallSafetyPolicy.swapConfirmed(8,before,after,mapOf(9L to setOf(1L,2L))))
        assertFalse(CallSafetyPolicy.swapConfirmed(1,before,before,emptyMap()))
        assertFalse(CallSafetyPolicy.swapConfirmed(1,before,mapOf(1L to 2,2L to 2),emptyMap()))
    }
    @Test fun alreadyExistingConferenceIsNotConfirmation(){
        val old=mapOf(9L to setOf(1L,2L))
        assertFalse(CallSafetyPolicy.conferenceConfirmed(1,old,old))
        assertTrue(CallSafetyPolicy.conferenceConfirmed(1,emptyMap(),old))
        assertFalse(CallSafetyPolicy.conferenceConfirmed(3,emptyMap(),old))
        assertTrue(CallSafetyPolicy.conferenceConfirmed(1,old,mapOf(9L to setOf(1L,2L,3L))))
    }
}
