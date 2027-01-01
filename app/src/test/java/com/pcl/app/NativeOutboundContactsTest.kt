package com.pcl.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class NativeOutboundContactsTest {
    @Test fun randomizedChunkAndFrameParity() {
        val random = Random(1938)
        for (max in listOf(1, 9, 60, 12000)) repeat(24) {
            val contacts = List(128 + random.nextInt(200)) {
                fun field() = buildString {
                    repeat(random.nextInt(0,100)) { append(random.nextInt(0,128).toChar()) }
                }
                Contact(field(), field())
            }
            val original = ContactPayload.chunks(contacts, max, nativeEnabled = false)!!
            var used = false
            val actual = ContactPayload.chunks(contacts, max, onNative = { used = true })!!
            assertEquals(NativeApp.AVAILABLE, used)
            assertEquals(original, actual)
            assertEquals(ContactPayload.fingerprint(original), ContactPayload.fingerprint(actual))
            val oldFrames = ContactPayload.frames(original, contacts.size)!!
            val newFrames = ContactPayload.frames(actual, contacts.size)!!
            assertEquals(oldFrames.size, newFrames.size)
            oldFrames.zip(newFrames).forEach { (old,new) -> assertArrayEquals(old,new) }
        }
    }

    @Test fun rawNativeAndFallbackBoundaries() {
        val unicode = List(128) { Contact(" 名 ", "١23") }
        assertEquals(ContactPayload.chunks(unicode,nativeEnabled=false), ContactPayload.chunks(unicode))
        val long = List(128) { Contact("x".repeat(65536), "1") }
        assertNull(ContactPayload.chunks(long))
        if (!NativeApp.AVAILABLE) return
        val out = CharArray(7) { '?' }; val chunk = intArrayOf(-1)
        assertEquals(-1,NativeApp.chunkContacts("a|b 1", intArrayOf(3,5), out, chunk,0))
        assertEquals(-1,NativeApp.chunkContacts("a|b 1", intArrayOf(5,2), out, chunk,12))
        assertEquals(-1,NativeApp.chunkContacts("aé 12", intArrayOf(3,5), out, chunk,12))
        assertEquals(1,NativeApp.chunkContacts("a|b 1", intArrayOf(3,5), out, chunk,12))
        assertEquals("a b\t1\n",out.concatToString(0,chunk[0]))
    }
}
