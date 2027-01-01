package com.pcl.app
import org.junit.Assert.*
import org.junit.Test

class AdvancedCallPolicyTest {
    @Test fun capabilityMatrixAndNativeFailClosed(){
        if(System.getProperty("n2k02.native.required")=="true")assertTrue(NativeApp.AVAILABLE)
        for(state in 0..4)for(caps in 0..31){
            assertEquals(0,AdvancedCallPolicy.mask(state,caps,false))
            if(NativeApp.AVAILABLE){
                val expected=when(state){
                    1 -> (if(caps and 1!=0)1 else 0) or (if(caps and 10!=0)8 else 0) or
                         (if(caps and 4!=0)4 else 0) or 16 or 32
                    2 -> (if(caps and 1!=0)if(caps and 16!=0)4 else 2 else 0) or 32
                    3 -> 96
                    4 -> 32
                    else -> 0
                }
                assertEquals(expected,AdvancedCallPolicy.mask(state,caps,true))
            }
        }
        if(NativeApp.AVAILABLE){
            for(d in "0123456789*#")assertTrue(AdvancedCallPolicy.digit(d.toString()))
        }
        for(d in listOf("","A","##","１２","|"))assertFalse(AdvancedCallPolicy.digit(d))
    }
    @Test fun boundedSnapshotRejectsMalformedAndDuplicateCalls(){
        val s=AdvancedSnapshot(2,listOf(AdvancedCall(7,1,49),AdvancedCall(9,2,36)))
        if(System.getProperty("n2k02.native.required")=="true")assertTrue(NativeApp.AVAILABLE)
        if(!NativeApp.AVAILABLE){
            assertNull(AdvancedSnapshot.parse("2",s.wire()))
            return
        }
        assertEquals(s,AdvancedSnapshot.parse("2",s.wire()))
        assertEquals(emptyList<AdvancedCall>(),AdvancedSnapshot.parse("3","")!!.calls)
        for(bad in listOf("0,1,1","7,5,1","7,1,128","7,1,1;7,2,2","7,1","x".repeat(513),
            (1..9).joinToString(";"){"${it},1,1"}))assertNull(AdvancedSnapshot.parse("2",bad))
        assertNull(AdvancedSnapshot.parse("0",""))
        for(bad in listOf("01,1,1","+1,1,1","１,1,1","1,1,00","1,1,1;","9223372036854775808,1,1"))
            assertNull(AdvancedSnapshot.parse("2",bad))
        for(bad in listOf("01","+1","１","9223372036854775808",""))assertNull(AdvancedSnapshot.parse(bad,""))
        val max=AdvancedSnapshot(Long.MAX_VALUE,listOf(AdvancedCall(Long.MAX_VALUE,4,127)))
        assertEquals(max,AdvancedSnapshot.parse(max.revision.toString(),max.wire()))
    }
    @Test fun nativeSnapshotsRoundTripCanonicalSyntheticRows(){
        if(System.getProperty("n2k02.native.required")=="true")assertTrue(NativeApp.AVAILABLE)
        if(!NativeApp.AVAILABLE)return
        val rng=kotlin.random.Random(983)
        repeat(2000){
            val ids=(1L..100L).shuffled(rng).take(rng.nextInt(9))
            val s=AdvancedSnapshot(rng.nextLong(1,Long.MAX_VALUE),
                ids.map{AdvancedCall(it,rng.nextInt(1,5),rng.nextInt(128))})
            assertEquals(s,AdvancedSnapshot.parse(s.revision.toString(),s.wire()))
        }
    }
    @Test fun snapshotAndRequestSequenceCannotBeReplayed(){
        val a=AdvancedSession()
        val one=AdvancedSnapshot(10,listOf(AdvancedCall(7,1,49)))
        assertTrue(a.update(one));assertFalse(a.update(one.copy(revision=9)))
        assertNull(a.begin(8,1,""));assertNull(a.begin(7,2,""))
        val r=a.begin(7,1,"")!!
        assertEquals(10L,r.revision);assertTrue(a.busy())
        assertNull(a.begin(7,1,""))
        assertFalse(a.finish(r.sequence+1,"old"))
        assertTrue(a.finish(r.sequence,"Confirmed"))
        assertFalse(a.finish(r.sequence,"replay"))
        assertTrue(a.accept(1));assertFalse(a.accept(1));assertFalse(a.accept(0));assertTrue(a.accept(2))
        assertFalse(a.accept(1))
        val other=AdvancedSession()
        assertFalse(other.finish(r.sequence,"stale"))
        assertTrue(other.accept(1))
    }
}
