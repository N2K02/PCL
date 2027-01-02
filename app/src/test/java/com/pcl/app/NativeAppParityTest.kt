package com.pcl.app

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeAppParityTest {
    @Test fun contactSnapshotCountMatchesParserIncludingUnicodeFallback() {
        val samples = listOf("fake\t123\nx\tbad\n".repeat(1000), "fake\t١\n".repeat(1000),
            "x\t\t7\n\tfoo\n\n99\n".repeat(1000), "   ".repeat(2000))
        for (s in samples) assertEquals(ContactPayload.parse(s).size, ContactPayload.count(s))
        if (java.lang.Boolean.getBoolean("n2k02.native.required")) assertTrue("native library must load", NativeApp.AVAILABLE)
        assumeTrue(NativeApp.AVAILABLE)
        for (s in samples.filter { it.all { c -> c.code <= 127 } }) assertEquals(ContactPayload.parse(s).size, NativeApp.countContacts(s))
        assertEquals(-1, NativeApp.countContacts("fake\t١"))
        assertEquals(-1, NativeApp.countContacts("x".repeat(ContactPayload.MAX_CHARS + 1)))
    }

    @Test fun nativeRowOffsetsMatchManagedSnapshotAcrossBoundaries() {
        val random = kotlin.random.Random(1457)
        val samples = mutableListOf(" α \t١\nname\t123".repeat(1000), "\t1\n".repeat(100001),
            "row\t8\r\nno\tbad\n\n \t\t7".repeat(1000), "x".repeat(6000))
        repeat(40) {
            samples += buildString {
                repeat(6000) {
                    append("ab\t9\n\r "[random.nextInt(7)])
                }
            }
        }
        for (s in samples) {
            assertEquals(ContactPayload.parse(s, nativeEnabled = false), ContactPayload.parse(s))
        }
        if (java.lang.Boolean.getBoolean("n2k02.native.required")) assertTrue(NativeApp.AVAILABLE)
        assumeTrue(NativeApp.AVAILABLE)
        assertArrayEquals(intArrayOf(0,1,3,4,4,7), NativeApp.contactRows("a\t1\n\t\t7"))
        assertArrayEquals(intArrayOf(), NativeApp.contactRows("bad\tbad"))
        assertNull(NativeApp.contactRows("name\t١"))
        assertNull(NativeApp.contactRows("\t1\n".repeat(100001)))
        assertNull(NativeApp.contactRows("x".repeat(ContactPayload.MAX_CHARS + 1)))
    }
}
