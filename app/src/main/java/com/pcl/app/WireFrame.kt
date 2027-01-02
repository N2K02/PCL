package com.pcl.app

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream

internal object WireFrame {
    const val TYPE_CMD = 1
    const val MAX_FRAME = 64 * 1024
    fun encode(cmd: String): ByteArray? =
        // UTF-8 cannot have fewer bytes than UTF-16 code units.
        if (cmd.length > MAX_FRAME) null else cmd.toByteArray(Charsets.UTF_8).takeIf { it.size <= MAX_FRAME }

    /** Only CONTACTS carries the entire remainder as payload, including any separators. */
    fun commandParts(message: String): List<String> =
        if (message.startsWith("CONTACTS|")) listOf("CONTACTS", message.substringAfter('|'))
        else message.split("|")
}

internal class FrameReader(private val input: DataInputStream) {
    private var buffer = ByteArray(1024)
    var type: Int = 0
        private set
    var length: Int = 0
        private set

    fun read() {
        type = input.readUnsignedByte()
        length = input.readInt()
        if (length < 0 || length > WireFrame.MAX_FRAME) throw IOException("bad data from peer")
        if (length > buffer.size) buffer = ByteArray(maxOf(length, buffer.size * 2).coerceAtMost(WireFrame.MAX_FRAME))
        input.readFully(buffer, 0, length)
    }

    fun command(): String = String(buffer, 0, length, Charsets.UTF_8)
}

class FrameWriter(stream: OutputStream) {
    // Scope contact transfer ownership to the lifetime of this exact socket.
    @Volatile internal var secure = false
    @Volatile internal var peerSupportsAdvancedCalls = false
    internal val advanced = AdvancedSession()
    @Volatile internal var peerSupportsLiveVoice = false
    internal val voiceQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile internal var peerSupportsLinkProbe = false
    internal val linkHealth = LinkHealth()
    internal val contactSendGate = ContactTransferGate()
    internal val contactRequestGate = ContactTransferGate()
    private val out = DataOutputStream(BufferedOutputStream(stream, 8192))

    @Synchronized
    fun writeCmd(payload: ByteArray): Long {
        require(payload.size <= WireFrame.MAX_FRAME) { "command exceeds frame limit" }
        out.writeByte(WireFrame.TYPE_CMD)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
        return payload.size.toLong() + 5L
    }
}

/** Stream opening can fail before a writer exists; still run the session's owner-guarded cleanup. */
internal inline fun withFrameWriter(
    openOutput: () -> OutputStream,
    run: (FrameWriter) -> Unit,
    cleanup: (FrameWriter?) -> Unit
) {
    var w: FrameWriter? = null
    try {
        val opened = FrameWriter(openOutput())
        w = opened
        run(opened)
    } finally {
        cleanup(w)
    }
}

/** A failed output opener has no writer identity, so it must still own this live socket. */
internal fun ownsFrameSession(
    currentSocket: Any?, sessionSocket: Any,
    currentWriter: FrameWriter?, sessionWriter: FrameWriter?, generationAlive: Boolean
): Boolean = if (sessionWriter != null) currentWriter === sessionWriter
    else generationAlive && currentSocket === sessionSocket && currentWriter == null
