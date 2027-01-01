package com.pcl.app
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class NativeSessionDomainTest {
    @Test fun contactReceiveLifecycleMatchesManaged() {
        val random = Random(408)
        val a = ContactReceiveSnapshot(); val b = ContactReceiveSnapshot(false)
        repeat(3000) {
            when(random.nextInt(5)) {
                0 -> { val h = if (random.nextBoolean()) "a".repeat(64) else "bad"
                    assertEquals(b.offer(h),a.offer(h)) }
                1 -> { a.begin();b.begin() }
                2 -> { val chunk = "Synthetic\t١" + it
                    assertEquals(b.append(chunk),a.append(chunk)) }
                3 -> assertEquals(b.end(),a.end())
                4 -> { a.clear();b.clear() }
            }
            assertEquals(NativeApp.AVAILABLE,a.lastUsedNative)
        }
        a.offer("a".repeat(64));b.offer("a".repeat(64));a.begin();b.begin()
        val max="x".repeat(ContactPayload.MAX_CHARS)
        assertTrue(a.append(max));assertTrue(b.append(max))
        assertFalse(a.append("x"));assertFalse(b.append("x"))
        assertEquals(b.end(),a.end())
    }

    @Test fun ringAndRecoveryMatchManagedIncludingStaleAck() {
        val random = Random(130)
        for(supported in listOf(true,false)) repeat(100) {
            val a=RemoteRingDeadline(1000,supported);val b=RemoteRingDeadline(1000,supported,false)
            var now = 1000L
            repeat(200) {
                now += random.nextLong(0,1100)
                val expected=random.nextLong(1,10);val received=random.nextLong(0,10)
                if (random.nextBoolean()) {
                    assertEquals(b.confirmQuery(received,expected,now),a.confirmQuery(received,expected,now))
                } else { a.confirm(now);b.confirm(now) }
                assertEquals(b.expired(now),a.expired(now))
                assertEquals(b.nextCheckIn(now),a.nextCheckIn(now))
                assertEquals(NativeApp.AVAILABLE,a.lastUsedNative)
            }
        }
        val a=SimCallRecoveryGuard();val b=SimCallRecoveryGuard(false)
        repeat(1000) {
            if(random.nextBoolean()){a.onDisconnect();b.onDisconnect()}
            val state=listOf(LinkService.CALL_IDLE,LinkService.CALL_RINGING,LinkService.CALL_OFFHOOK).random(random)
            assertEquals(b.shouldTrack(state),a.shouldTrack(state))
            assertEquals(b.suppressing,a.suppressing)
        }
    }
}
