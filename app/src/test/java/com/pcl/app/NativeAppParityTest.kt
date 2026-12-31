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
}
