package com.pcl.app
import org.junit.Assert.*
import org.junit.Test

class NativeLinkPolicyTest {
    @Test fun nativeAndManagedPolicyParity() {
        if (System.getProperty("n2k02.native.required")=="true") assertTrue(NativeApp.AVAILABLE)
        val a=LinkPolicy();val b=LinkPolicy(false)
        for (d in listOf(3000L,6000L,12000L,24000L,30000L)) for(reset in listOf(false,true)) {
            assertEquals(b.nextDelay(d,reset),a.nextDelay(d,reset))
            if(NativeApp.AVAILABLE) assertEquals(b.nextDelay(d,reset),NativeApp.linkPolicy(0,d,if(reset)1 else 0,0,0))
        }
        for (q in 0..128) assertEquals(b.batchSize(q),a.batchSize(q))
        for (id in 0L..2L) for(now in listOf(99L,100L,101L,5099L,5100L,Long.MAX_VALUE)) {
            assertEquals(b.roundTrip(1,id,100,now),a.roundTrip(1,id,100,now))
        }
        for (now in listOf(0L,999L,1000L,1001L,Long.MAX_VALUE)) assertEquals(b.replyAllowed(now,0),a.replyAllowed(now,0))
        if(NativeApp.AVAILABLE) {
            assertEquals(2L,NativeApp.linkPolicy(2,0,0,0,0))
            assertEquals(1L,NativeApp.linkPolicy(2,1,0,0,0))
            assertEquals(-1L,NativeApp.linkPolicy(1,1,2,100,101))
            assertEquals(1L,NativeApp.linkPolicy(1,1,1,100,101))
            assertEquals(-1L,NativeApp.linkPolicy(1,1,1,100,5100))
        }
    }
    @Test fun probeIsSessionScopedCorrelatedAndBounded() {
        for(native in listOf(false,true)) {
            val h=LinkHealth(LinkPolicy(native))
            val other=LinkHealth(LinkPolicy(native))
            val id=h.begin(100)!!
            assertTrue(h.testing())
            assertNull(h.begin(101))
            assertFalse(other.complete(id,101))
            assertFalse(h.complete(id+1,101))
            assertFalse(h.expire(id,5099))
            assertTrue(h.complete(id,125))
            assertEquals("Peer responded in 25 ms",h.description())
            assertFalse(h.complete(id,126))
            val next=h.begin(200)!!
            assertFalse(h.expire(id,5200))
            assertFalse(h.complete(next,5200))
            assertTrue(h.expire(next,5200))
            assertFalse(h.testing())
            assertEquals("No response within 5 seconds",h.description())
            assertTrue(h.allowReply(1,0))
            assertFalse(h.allowReply(2,999))
            assertTrue(h.allowReply(2,1000))
            assertFalse(h.allowReply(0,2000))
        }
    }
    @Test fun queuedCallCommandsShortenContactBatchWithoutReordering() {
        val policy=LinkPolicy()
        val cursor=ContactFrameCursor(listOf(1,2,3,4).map{byteArrayOf(it.toByte())})
        val out=mutableListOf<Int>()
        cursor.writeBatch(policy.batchSize(1)){out+=it[0].toInt()}
        assertEquals(listOf(1),out)
        out+=99
        cursor.writeBatch(policy.batchSize(0)){out+=it[0].toInt()}
        cursor.writeBatch(policy.batchSize(1)){out+=it[0].toInt()}
        assertEquals(listOf(1,99,2,3,4),out)
        assertFalse(cursor.hasNext())
    }
}
