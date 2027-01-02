package com.pcl.app

import java.security.MessageDigest

data class Contact(val name: String, val number: String) {
    /** What appears inside the dial box after picking a suggestion. */
    fun label(): String = if (name.isEmpty()) number else "$number  ·  $name"
}

/** Wire snapshot limits shared by both sender and receiver. */
internal object ContactPayload {
    const val MAX_CHARS = 8_000_000
    private const val PREFIX = "CONTACTS|"

    private fun clean(s: String): String =
        s.replace('|', ' ').replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

    fun chunks(list: List<Contact>, maxChars: Int = 12000, nativeEnabled: Boolean = true, onNative: Runnable? = null): List<String>? {
        require(maxChars in 1..12000)
        if (nativeEnabled && NativeApp.AVAILABLE) nativeChunks(list, maxChars)?.let { onNative?.run(); return it }
        return managedChunks(list, maxChars)
    }

    // Batch packing has no contact cache, and the wire format/hash remain
    // unchanged. Small or Unicode snapshots use the original complete path.
    private fun nativeChunks(list: List<Contact>, maxChars: Int): List<String>? {
        if (list.size !in 128..30_000) return null
        var rawSize = 0
        for (contact in list) {
            if (contact.name.length > WireFrame.MAX_FRAME || contact.number.length > WireFrame.MAX_FRAME) return null
            val n = contact.name.length + contact.number.length
            if (n > MAX_CHARS - rawSize) return null
            rawSize += n
        }
        if (rawSize > MAX_CHARS - 2 * list.size) return null
        val raw = StringBuilder(rawSize)
        val ends = IntArray(list.size * 2)
        list.forEachIndexed { i, c ->
            raw.append(c.name)
            ends[2*i] = raw.length
            raw.append(c.number)
            ends[2*i+1] = raw.length
        }
        val out = CharArray(rawSize + 2 * list.size)
        val chunkEnds = IntArray(list.size)
        val count = try { NativeApp.chunkContacts(raw.toString(), ends, out, chunkEnds, maxChars) }
            catch (_: LinkageError) { -1 }
        if (count !in 1..chunkEnds.size) return null
        var last = 0
        return buildList {
            for (i in 0 until count) {
                val end = chunkEnds[i]
                if (end <= last || end > out.size || out[end-1] != '\n' ||
                    end-last > WireFrame.MAX_FRAME-PREFIX.length) return null
                add(out.concatToString(last, end))
                last = end
            }
        }
    }

    private fun managedChunks(list: List<Contact>, maxChars: Int): List<String>? {
        require(maxChars in 1..12000)
        val result = ArrayList<String>()
        val current = StringBuilder()
        var total = 0
        for (contact in list) {
            if (contact.name.length > WireFrame.MAX_FRAME || contact.number.length > WireFrame.MAX_FRAME) return null
            val line = clean(contact.name) + "\t" + clean(contact.number) + "\n"
            // Keep the same serialized rows/fingerprint; chunk boundaries may vary.
            if (line.length > MAX_CHARS - total) return null
            total += line.length
            if (current.isNotEmpty() && current.length + line.length > maxChars) {
                result += current.toString()
                current.setLength(0)
            }
            // Most rows are bounded by the conservative 12K UTF-16 chunk size.
            // Validate an exceptional long row against its actual UTF-8 frame length.
            if (line.length > maxChars) {
                if (WireFrame.encode(PREFIX + line) == null) return null
                result += line
            } else {
                current.append(line)
            }
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    fun fingerprint(chunks: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (chunk in chunks) digest.update(chunk.toByteArray(Charsets.UTF_8))
        return hex(digest.digest())
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun frames(chunks: List<String>, count: Int): List<ByteArray>? {
        val frames = ArrayList<ByteArray>(chunks.size + 4)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0
        for (chunk in chunks) {
            if (chunk.length > MAX_CHARS - total) return null
            total += chunk.length
            val frame = WireFrame.encode(PREFIX + chunk) ?: return null
            digest.update(frame, PREFIX.length, frame.size - PREFIX.length)
            frames += frame
        }
        // Bind the checksum to the exact outgoing bytes, not a previous address-book read.
        frames.add(0, WireFrame.encode("CONTACTS_BEGIN")!!)
        frames.add(0, WireFrame.encode("CONTACTS_HASH|${hex(digest.digest())}|$count")!!)
        frames += WireFrame.encode("CONTACTS_END")!!
        frames += WireFrame.encode("CONTACTS_RESULT|OK|$count")!!
        return frames
    }

    // LF-only splitting preserves the saved TSV format. Do not materialize every
    // line or a second digits-only string, and avoid building Contact objects
    // just to count the already verified snapshot.
    private inline fun rows(data: String, row: (Int, Int, Int) -> Unit) {
        var start = 0
        while (start < data.length) {
            val end = data.indexOf('\n', start).let { if (it < 0) data.length else it }
            var split = start
            while (split < end && data[split] != '\t') split++
            if (split < end) {
                var i = split + 1
                while (i < end && !data[i].isDigit()) i++
                if (i < end) row(start, split, end)
            }
            start = end + 1
        }
    }

    fun parse(data: String, nativeEnabled: Boolean = true): List<Contact> {
        if (nativeEnabled && NativeApp.AVAILABLE && data.length in 4096..MAX_CHARS) {
            val indices = try { NativeApp.contactRows(data) } catch (_: LinkageError) { null }
            if (indices != null && indices.size % 3 == 0 && indices.size <= 300_000) {
                var previous = -1
                var valid = true
                for (i in indices.indices step 3) {
                    val start = indices[i]
                    val split = indices[i + 1]
                    val end = indices[i + 2]
                    if (start <= previous || start < 0 || split < start || end <= split || end > data.length ||
                        data[split] != '\t' || (end < data.length && data[end] != '\n') ||
                        (start > 0 && data[start - 1] != '\n')) {
                        valid = false
                        break
                    }
                    previous = end
                }
                if (valid) return List(indices.size / 3) { row ->
                    val i = row * 3
                    Contact(data.substring(indices[i], indices[i+1]).trim(), data.substring(indices[i+1]+1, indices[i+2]).trim())
                }
            }
        }
        return buildList {
            rows(data) { start, split, end ->
                add(Contact(data.substring(start, split).trim(), data.substring(split + 1, end).trim()))
            }
        }
    }

    fun count(data: String): Int {
        // Preserve all existing Unicode digit semantics by falling back on non-ASCII input.
        if (NativeApp.AVAILABLE && data.length in 4096..MAX_CHARS) {
            val count = try { NativeApp.countContacts(data) } catch (_: LinkageError) { -1 }
            if (count >= 0) return count
        }
        var n = 0
        rows(data) { _, _, _ -> n++ }
        return n
    }
}


/** One active transfer per socket; stale completion never releases a replacement. */
internal class ContactTransferGate {
    class Lease internal constructor(internal val owner: Any)
    private var active: Lease? = null

    @Synchronized fun claim(owner: Any): Lease? {
        if (active?.owner === owner) return null
        return Lease(owner).also { active = it }
    }
    @Synchronized fun owns(lease: Lease): Boolean = active === lease
    @Synchronized fun finish(lease: Lease) {
        if (active === lease) active = null
    }
    @Synchronized fun clear(owner: Any) {
        if (active?.owner === owner) active = null
    }
    @Synchronized fun busy(owner: Any): Boolean = active?.owner === owner
}

/** Bind each received snapshot to the checksum offered immediately before BEGIN. */
internal class ContactReceiveSnapshot(private val nativeEnabled: Boolean = true) {
    data class Completed(val data: String?, val hash: String?)
    private var offered: String? = null
    private var receivingHash: String? = null
    private var buffer: StringBuilder? = null
    var lastUsedNative = false
        private set

    /** Pure packed state is only flags and length; actual hash/blob never cross JNI. */
    private fun state(): Long = (if (offered != null) 1L else 0L) or
        (if (receivingHash != null) 2L else 0L) or (if (buffer != null) 4L else 0L) or
        ((buffer?.length?.toLong() ?: 0L) shl 3)

    private fun step(op: Int, arg: Long = 0): Long? {
        lastUsedNative = false
        if (!nativeEnabled || !NativeApp.AVAILABLE) return null
        val previous = state()
        val result = try { NativeApp.receiveState(previous, op, arg) } catch (_: LinkageError) { -1L }
        if (result < 0L || result and (((1L shl 27) - 1) or (1L shl 32)).inv() != 0L) return null
        val length = (result and ((1L shl 27) - 1)) ushr 3
        if (length > ContactPayload.MAX_CHARS || (result and 4L == 0L && length != 0L)) return null
        lastUsedNative = true
        return result
    }

    fun offer(hash: String): Boolean {
        val valid = if (nativeEnabled && NativeApp.AVAILABLE)
            try { NativeApp.contactHashFormat(hash).takeIf { it in 0..1 }?.let { it == 1 } }
            catch (_: LinkageError) { null }
        else null
        val accepted = valid ?: hash.matches(Regex("[a-fA-F0-9]{64}"))
        val next = step(0, if (accepted) 1L else 0L)
        offered = hash.takeIf { accepted && (next == null || next and 1L != 0L) }
        return offered != null
    }

    fun begin() {
        val next = step(1)
        receivingHash = offered.takeIf { next == null || next and 2L != 0L }
        buffer = if (next == null || next and 4L != 0L) StringBuilder() else null
    }

    fun append(chunk: String): Boolean {
        val next = step(2, chunk.length.toLong())
        val current = buffer ?: return true
        if ((next != null && next and (1L shl 32) != 0L) ||
            (next == null && chunk.length > ContactPayload.MAX_CHARS - current.length)) {
            buffer = null
            return false
        }
        // Bound Kotlin allocation too; no native result can allow oversized data.
        if (chunk.length > ContactPayload.MAX_CHARS - current.length) {
            buffer = null
            return false
        }
        current.append(chunk)
        return true
    }

    fun end(): Completed {
        step(3)
        val result = Completed(buffer?.toString(), receivingHash)
        buffer = null
        receivingHash = null
        return result
    }

    fun clear() {
        step(4)
        offered = null
        receivingHash = null
        buffer = null
    }
}


/** Keep urgent call commands schedulable between contact batches. */
internal class ContactFrameCursor(frames: List<ByteArray>) {
    private val iterator = frames.iterator()
    fun hasNext(): Boolean = iterator.hasNext()
    fun writeBatch(maxFrames: Int = 2, write: (ByteArray) -> Unit) {
        repeat(maxFrames.coerceIn(1, 2)) { if (iterator.hasNext()) write(iterator.next()) }
    }
}
