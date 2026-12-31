package com.pcl.app

import org.junit.Assert.*
import org.junit.Test

/** Synthetic native-load test runs against the actual signed release APK, without phone data. */
class NativeAppDeviceTest {
    @Test fun nativeKernelLoadsAndMatchesExpectedOutput() {
        assertTrue("native library must load in minified Android app", NativeApp.AVAILABLE)
        val sample = "fake\t123\nignored\tfoo\nfake\t\t7\n".repeat(1000)
        assertEquals(2000, NativeApp.countContacts(sample))
        assertEquals(-1, NativeApp.countContacts("fake\t١"))
    }
}
