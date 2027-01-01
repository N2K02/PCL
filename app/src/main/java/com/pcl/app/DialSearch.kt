package com.pcl.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale

/** The dialpad uses the same T9 matching, order and exact digit deduplication.
 * The optional native index contains only canonical T9 digits and number digits,
 * never names, and belongs to this immutable contact-list snapshot. */
internal class DialSearch(private val contacts: List<Contact>, private val nativeEnabled: Boolean = true) {
    private data class Index(val text: ByteBuffer, val ends: ByteBuffer)
    private data class ManagedRow(val contact: Contact, val words: List<String>, val digits: String)
    private val index = if (nativeEnabled && NativeApp.AVAILABLE && contacts.size in 64..MAX_ROWS)
        buildIndex(contacts) else null
    private val managedRows by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        contacts.map { ManagedRow(it, words(it.name), digits(it.number)) }
    }

    var lastUsedNative: Boolean = false
        private set

    fun find(typed: String, limit: Int): List<Contact> {
        lastUsedNative = false
        require(limit >= 0)
        val query = digits(typed)
        if (query.length < 2 || limit == 0) return emptyList()
        if (index != null && query.length <= 256 && limit in 1..50) {
            val result = IntArray(limit)
            val count = try { NativeApp.searchDial(index.text, index.ends, query, limit, result) }
                catch (_: LinkageError) { -1 }
            if (count in 0..limit && (0 until count).all { result[it] in contacts.indices } &&
                (0 until count).all { i -> (0 until i).none { j -> result[i] == result[j] } }) {
                lastUsedNative = true
                return List(count) { contacts[result[it]] }
            }
        }
        return managed(query, limit)
    }

    private fun managed(query: String, limit: Int): List<Contact> {
        val seen = HashSet<String>()
        val out = ArrayList<Contact>(minOf(limit, contacts.size))
        for (byName in listOf(true, false)) {
            for (row in managedRows) {
                val match = if (byName) row.words.any { it.startsWith(query) } ||
                    row.words.joinToString("").startsWith(query) else row.digits.contains(query)
                if (match && seen.add(row.digits)) {
                    out += row.contact
                    if (out.size == limit) return out
                }
            }
        }
        return out
    }

    companion object {
        private const val MAX_ROWS = 30_000
        private const val MAX_TEXT = 1_000_000

        private fun buildIndex(contacts: List<Contact>): Index? {
            val text = StringBuilder()
            val ends = IntArray(contacts.size * 2)
            for ((i, contact) in contacts.withIndex()) {
                // Avoid preparing an unexpectedly enormous individual value.
                if (contact.name.length > MAX_TEXT || contact.number.length > MAX_TEXT) return null
                val name = words(contact.name).joinToString("\u0000")
                val number = digits(contact.number)
                if (name.length > MAX_TEXT - text.length || number.length > MAX_TEXT - text.length - name.length) return null
                text.append(name)
                ends[i * 2] = text.length
                text.append(number)
                ends[i * 2 + 1] = text.length
            }
            if (text.isEmpty()) return null
            return try {
                val data = ByteBuffer.allocateDirect(text.length * 2).order(ByteOrder.nativeOrder())
                for (i in text.indices) data.putChar(text[i])
                data.flip()
                val boundaries = ByteBuffer.allocateDirect(ends.size * 4).order(ByteOrder.nativeOrder())
                for (end in ends) boundaries.putInt(end)
                boundaries.flip()
                Index(data.asReadOnlyBuffer(), boundaries.asReadOnlyBuffer())
            } catch (_: OutOfMemoryError) {
                // Only optional bounded index allocation failed; retain the old managed behavior.
                null
            }
        }

        private fun words(name: String): List<String> =
            name.split(' ', '-', '.').filter { it.isNotBlank() }.map(::t9)
        private fun digits(s: String): String = s.filter { it.isDigit() }
        private fun t9(word: String): String {
            val plain = Normalizer.normalize(word.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .filter { it.code < 0x300 || it.code > 0x36f }
            return plain.map { ch ->
                when (ch) {
                    in 'a'..'c' -> '2'; in 'd'..'f' -> '3'; in 'g'..'i' -> '4'; in 'j'..'l' -> '5'
                    in 'm'..'o' -> '6'; in 'p'..'s' -> '7'; in 't'..'v' -> '8'; in 'w'..'z' -> '9'
                    in '0'..'9' -> ch
                    else -> '_'
                }
            }.joinToString("")
        }
    }
}

/** A contact refresh may overlap a previous index build. Old snapshots cannot
 * replace the list/index selected by a newer refresh. */
internal class ContactLoadGeneration {
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    fun start(): Long = epoch.incrementAndGet()
    fun accepts(value: Long): Boolean = epoch.get() == value
}
