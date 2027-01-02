package com.pcl.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class NativeDialSearchTest {
    // Independent original NameBook algorithm, including joined T9 prefix,
    // Unicode digit identity, name-first priority and deduplication.
    private fun old(list: List<Contact>, typed: String, limit: Int): List<Contact> {
        val q = typed.filter { it.isDigit() }
        if (q.length < 2) return emptyList()
        fun t9(word: String): String =
            Normalizer.normalize(word.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .filter { it.code < 0x300 || it.code > 0x36f }.map { c ->
                    when (c) {
                        in 'a'..'c' -> '2'; in 'd'..'f' -> '3'; in 'g'..'i' -> '4'; in 'j'..'l' -> '5'
                        in 'm'..'o' -> '6'; in 'p'..'s' -> '7'; in 't'..'v' -> '8'; in 'w'..'z' -> '9'
                        in '0'..'9' -> c
                        else -> '_'
                    }
                }.joinToString("")
        val entries = list.map { it to it.name.split(' ', '-', '.').filter { w -> w.isNotBlank() }.map(::t9) }
        val byName = entries.filter { (_, words) -> words.any { it.startsWith(q) } || words.joinToString("").startsWith(q) }.map { it.first }
        val byDigits = list.filter { it.number.filter { c -> c.isDigit() }.contains(q) }
        return (byName + byDigits).distinctBy { it.number.filter { c -> c.isDigit() } }.take(limit)
    }

    @Test fun randomizedExactProductionPathAndForcedFallback() {
        val rng = kotlin.random.Random(42117)
        val names = listOf("Joan", "Jö An", "Élie-Marie", "123-abc", "東方", "😀", "µ", "A.B", "", "İpek", "é", "No\u0000Name")
        repeat(24) {
            val contacts = List(200) { i ->
                Contact(names[rng.nextInt(names.size)] + " " + rng.nextInt(10),
                    if (i % 7 == 0) "١٢٣٤" else "+555 " + rng.nextInt(10_000))
            } + listOf(Contact("Joan","123"), Contact("Jö An","123"), Contact("Joan Doe","555"))
            val candidate = DialSearch(contacts)
            val fallback = DialSearch(contacts, nativeEnabled = false)
            for (q in listOf("","1","+562","562","555","١٢","1000","0000","1 2","28","9999")) {
                for (limit in listOf(0,2,50,51)) {
                    val expected = old(contacts,q,limit)
                    assertEquals(expected,candidate.find(q,limit))
                    assertEquals(expected,fallback.find(q,limit))
                    assertEquals(NativeApp.AVAILABLE && q.count { it.isDigit() } >= 2 && limit in 1..50,
                        candidate.lastUsedNative)
                    assertFalse(fallback.lastUsedNative)
                }
            }
        }
    }

    @Test fun nativeBuffersRejectHeapAndMalformedOffsets() {
        if (java.lang.Boolean.getBoolean("n2k02.native.required")) assertTrue(NativeApp.AVAILABLE)
        if (!NativeApp.AVAILABLE) return
        val text = ByteBuffer.allocateDirect(10).order(ByteOrder.nativeOrder())
        "56123".forEach { text.putChar(it) }
        val ends = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        ends.putInt(2).putInt(5)
        val out = intArrayOf(77,88)
        assertEquals(1,NativeApp.searchDial(text,ends,"56",2,out))
        assertEquals(0,out[0])
        assertEquals(-1,NativeApp.searchDial(ByteBuffer.allocate(10),ends,"56",2,out))
        ends.putInt(0,100)
        assertEquals(-1,NativeApp.searchDial(text,ends,"56",2,out))
        assertEquals(-1,NativeApp.searchDial(text,ends,"5",2,out))
        assertEquals(-1,NativeApp.searchDial(text,ends,"56",51,out))
    }

    @Test fun overlappingContactLoadsOnlyPublishLatestSnapshot() {
        val generation = ContactLoadGeneration()
        val old = generation.start()
        val newer = generation.start()
        assertFalse(generation.accepts(old))
        assertTrue(generation.accepts(newer))
    }

    @Test fun smallAndOversizedIndexFallBackWithoutReordering() {
        val small = listOf(Contact("Joan","777"),Contact("Other","562"))
        val search = DialSearch(small)
        assertEquals(old(small,"562",2),search.find("562",2))
        assertFalse(search.lastUsedNative)
        val large = List(30_001) { Contact("Joan",(it+10000).toString()) }
        val over = DialSearch(large)
        assertEquals(large.take(2),over.find("562",2))
        assertFalse(over.lastUsedNative)
    }
}
