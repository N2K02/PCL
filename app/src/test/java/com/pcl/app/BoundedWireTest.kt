package com.pcl.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import kotlin.system.measureNanoTime

class BoundedWireTest {
    @Test fun roundTripExactBytesAndReuse() {
        val out = ByteArrayOutputStream()
        val w = FrameWriter(out)
        val commands = listOf("HELLO|remote|12", "CONTACTS|" + "é".repeat(2000), "", "AUDIO_QUERY|2")
        val legacy = ByteArrayOutputStream()
        val expected = DataOutputStream(legacy)
        for (cmd in commands) {
            val bytes = cmd.toByteArray(Charsets.UTF_8)
            expected.writeByte(1)
            expected.writeInt(bytes.size)
            expected.write(bytes)
            assertEquals(bytes.size + 5L, w.writeCmd(WireFrame.encode(cmd)!!))
        }
        assertArrayEquals(legacy.toByteArray(), out.toByteArray())
        val r = FrameReader(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        for (cmd in commands) {
            r.read()
            assertEquals(1, r.type)
            assertEquals(cmd.toByteArray(Charsets.UTF_8).size, r.length)
            assertEquals(cmd, r.command())
        }
        assertThrows(EOFException::class.java) { r.read() }
    }

    @Test fun boundaryUsesBytesAndWritesNothingOnRejection() {
        val max = "é".repeat(32768)
        assertEquals(WireFrame.MAX_FRAME, WireFrame.encode(max)!!.size)
        assertNull(WireFrame.encode(max + "x"))
        assertNull(WireFrame.encode("x".repeat(WireFrame.MAX_FRAME + 1)))
        val out = ByteArrayOutputStream()
        val w = FrameWriter(out)
        assertThrows(IllegalArgumentException::class.java) { w.writeCmd(ByteArray(WireFrame.MAX_FRAME + 1)) }
        assertEquals(0, out.size())
        w.writeCmd(WireFrame.encode(max)!!)
        val r = FrameReader(DataInputStream(ByteArrayInputStream(out.toByteArray())))
        r.read()
        assertEquals(max, r.command())
    }

    @Test fun badFrameLengthsAndTruncatedData() {
        for (size in listOf(-1, WireFrame.MAX_FRAME + 1, Int.MAX_VALUE, 3)) {
            val data = ByteArrayOutputStream()
            DataOutputStream(data).apply { writeByte(1); writeInt(size); writeByte(1) }
            val r = FrameReader(DataInputStream(ByteArrayInputStream(data.toByteArray())))
            assertThrows(IOException::class.java) { r.read() }
        }
    }

    @Test fun preservesCommandPayloadAndOtherFields() {
        assertEquals(listOf("CONTACTS", "row|number\n"), WireFrame.commandParts("CONTACTS|row|number\n"))
        assertEquals(listOf("CONTACTS", ""), WireFrame.commandParts("CONTACTS|"))
        assertEquals(listOf("CONTACTS"), WireFrame.commandParts("CONTACTS"))
        assertEquals(listOf("HELLO", "REMOTE", "12", ""), WireFrame.commandParts("HELLO|REMOTE|12|"))
    }

    private fun legacy(data: String): List<Contact> = data.split('\n').mapNotNull { line ->
        val i = line.indexOf('\t')
        if (i < 0) null else {
            val number = line.substring(i + 1).trim()
            if (number.filter { it.isDigit() }.isEmpty()) null else Contact(line.substring(0, i).trim(), number)
        }
    }

    @Test fun contactParseAndCountParity() {
        val rows = listOf("", "\t", "bad", " synthetic \t 0001 ", "name\t١٢٣", "x\tword", "x\t2\t3", "with\r\t4\r", "\t7", "x\t", "no separator")
        val text = rows.joinToString("\n")
        assertEquals(legacy(text), ContactPayload.parse(text))
        assertEquals(legacy(text).size, ContactPayload.count(text))
        assertEquals(0, ContactPayload.count("x\n".repeat(100_000)))
    }

    @Test fun chunkingPreservesRowsAndPreflightsEveryFrame() {
        val contacts = listOf(Contact(" synthetic|name\t", " 0000 "), Contact("a".repeat(15000), "0001"), Contact("é".repeat(16000), "0002"))
        val chunks = ContactPayload.chunks(contacts)!!
        assertEquals("synthetic name\t0000\n" + "a".repeat(15000) + "\t0001\n" + "é".repeat(16000) + "\t0002\n", chunks.joinToString(""))
        val frames = ContactPayload.frames(chunks, contacts.size)!!
        assertEquals("CONTACTS_HASH|${ContactPayload.fingerprint(chunks)}|3", frames.first().toString(Charsets.UTF_8))
        assertEquals("CONTACTS_BEGIN", frames[1].toString(Charsets.UTF_8))
        assertEquals(chunks.joinToString(""), frames.drop(2).dropLast(2).joinToString("") { it.toString(Charsets.UTF_8).substringAfter('|') })
        assertEquals("CONTACTS_RESULT|OK|3", frames.last().toString(Charsets.UTF_8))
        assertTrue(frames.all { it.size <= WireFrame.MAX_FRAME })
        assertNull(ContactPayload.chunks(listOf(Contact("é".repeat(32768), "0000"))))
        assertNull(ContactPayload.frames(listOf("x".repeat(65536)), 1))
        assertNull(ContactPayload.chunks(List(1000) { Contact("x".repeat(9_000), "0000") }))
    }

    @Test fun transferLeaseCoalescesRequestsAndRetainsUrgentYield() {
        val gate = ContactTransferGate()
        val first = Any()
        val second = Any()
        val active = gate.claim(first)!!
        assertTrue(gate.owns(active))
        val frames = listOf("HASH", "BEGIN", "CONTACTS", "CONTACTS_END", "RESULT").map { it.toByteArray(Charsets.UTF_8) }
        val cursor = ContactFrameCursor(frames)
        val schedule = mutableListOf<String>()
        cursor.writeBatch { schedule += it.toString(Charsets.UTF_8) }
        assertTrue(cursor.hasNext())
        // An urgent call command gets the writer after exactly two contact frames.
        schedule += "ANSWER"
        assertNull(gate.claim(first)) // duplicate SYNC_CONTACTS while sending
        cursor.writeBatch { schedule += it.toString(Charsets.UTF_8) }
        cursor.writeBatch { schedule += it.toString(Charsets.UTF_8) }
        assertFalse(cursor.hasNext())
        gate.finish(active)
        assertEquals(listOf("HASH", "BEGIN", "ANSWER", "CONTACTS", "CONTACTS_END", "RESULT"), schedule)
        val retry = gate.claim(first)!!
        val replacement = gate.claim(second)!!
        gate.finish(retry)
        gate.clear(first)
        assertTrue(gate.owns(replacement))
        gate.finish(replacement)
        assertFalse(gate.busy(second))
    }

    @Test fun snapshotChecksumRecomputedAndBoundToBegin() {
        val initial = ContactPayload.chunks(listOf(Contact("Synthetic old", "0000")))!!
        val current = ContactPayload.chunks(listOf(Contact("Synthetic changed", "0001")))!!
        val oldHash = ContactPayload.fingerprint(initial)
        val currentHash = ContactPayload.fingerprint(current)
        val actual = java.security.MessageDigest.getInstance("SHA-256")
            .digest(current.joinToString("").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        assertNotEquals(oldHash, currentHash)
        assertEquals(actual, currentHash)
        val frames = ContactPayload.frames(current, 1)!!
        assertEquals("CONTACTS_HASH|$currentHash|1", frames[0].toString(Charsets.UTF_8))
        val receiver = ContactReceiveSnapshot()
        assertTrue(receiver.offer(oldHash))
        assertTrue(receiver.offer(currentHash))
        receiver.begin()
        // An unrelated later HASH must not relabel bytes already in flight.
        receiver.offer(oldHash)
        assertTrue(receiver.append(current.single()))
        val completed = receiver.end()
        assertEquals(currentHash, completed.hash)
        assertEquals(current.joinToString(""), completed.data)
        receiver.clear()
        receiver.begin()
        assertNull(receiver.end().hash)
        assertFalse(receiver.offer("invalid"))
    }

    @Test fun oversizedReceiveSnapshotIsDiscarded() {
        val receiver = ContactReceiveSnapshot()
        receiver.offer("a".repeat(64))
        receiver.begin()
        val part = "x".repeat(1_000_000)
        repeat(8) { assertTrue(receiver.append(part)) }
        assertFalse(receiver.append("x"))
        assertNull(receiver.end().data)
    }

    @Test fun outputAndInputStreamInitializationFailuresAlwaysCleanUpOwnedSession() {
        val socket = Any()
        for (failOutput in listOf(true, false)) {
            var currentWriter: FrameWriter? = null
            var cleanups = 0
            var ranBody = false
            val failure = IOException(if (failOutput) "output unavailable" else "input unavailable")
            val caught = assertThrows(IOException::class.java) {
                withFrameWriter(openOutput = {
                    if (failOutput) throw failure
                    ByteArrayOutputStream()
                }, run = { w ->
                    ranBody = true
                    currentWriter = w
                    // Synthetic input-stream getter failure, before FrameReader can run.
                    throw failure
                }) { w ->
                    assertTrue(ownsFrameSession(socket, socket, currentWriter, w, true))
                    assertEquals(currentWriter, w)
                    cleanups++
                    currentWriter = null
                }
            }
            assertSame(failure, caught)
            assertEquals(!failOutput, ranBody)
            assertEquals(1, cleanups)
        }
    }

    @Test fun streamSetupCleanupCannotClearAReplacementSession() {
        val originalSocket = Any()
        val replacementSocket = Any()
        val replacementWriter = FrameWriter(ByteArrayOutputStream())
        val oldWriter = FrameWriter(ByteArrayOutputStream())
        assertFalse(ownsFrameSession(replacementSocket, originalSocket, replacementWriter, null, false))
        assertFalse(ownsFrameSession(replacementSocket, originalSocket, replacementWriter, oldWriter, false))
        assertFalse(ownsFrameSession(replacementSocket, originalSocket, null, null, true))
        assertFalse(ownsFrameSession(originalSocket, originalSocket, null, null, false))
        // closeSocket may clear the socket before the original writer's read fails.
        assertTrue(ownsFrameSession(null, originalSocket, oldWriter, oldWriter, true))
    }

    @Test fun syntheticContactCountBenchmark() {
        val text = (1..30000).joinToString("\n") { "Synthetic $it\t0000$it" }
        repeat(4) { assertEquals(30000, legacy(text).size); assertEquals(30000, ContactPayload.count(text)) }
        var old = 0L
        var improved = 0L
        repeat(5) {
            old += measureNanoTime { assertEquals(30000, legacy(text).size) }
            improved += measureNanoTime { assertEquals(30000, ContactPayload.count(text)) }
        }
        println("synthetic contacts=30000: legacy parse/count ${old / 5 / 1e6}ms; bounded count ${improved / 5 / 1e6}ms")
    }
}
