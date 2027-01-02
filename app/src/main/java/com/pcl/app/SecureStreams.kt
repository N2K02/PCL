package com.pcl.app

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** JNI transport object is thread-safe, with no native lock held across socket I/O. */
internal class SecureSession private constructor(private var handle: Long) : AutoCloseable {
    @Synchronized fun step(op: Int, input: ByteArray, outputSize: Int): ByteArray {
        if (handle == 0L || outputSize !in 0..MAX_RECORD) throw IOException("Secure link is closed")
        val output = ByteArray(outputSize)
        val n = try { NativeApp.secureStep(handle, op, input, output) } catch (_: LinkageError) { -1 }
        if (n != outputSize) {
            output.fill(0)
            close()
            throw IOException("Secure link authentication failed")
        }
        return output
    }

    @Synchronized override fun close() {
        val h = handle
        handle = 0
        if (h != 0L) NativeApp.closeSecureSession(h)
    }

    companion object {
        const val HANDSHAKE_BYTES = 48
        const val MAX_RECORD = 65_535
        const val MAX_PLAINTEXT = MAX_RECORD - 16
        fun create(key: ByteArray, initiator: Boolean): SecureSession {
            if (key.size != 32 || !NativeApp.AVAILABLE) throw IOException("Secure link unavailable")
            val handle = try { NativeApp.newSecureSession(key, initiator) } catch (_: LinkageError) { 0L }
            if (handle == 0L) throw IOException("Secure link initialization failed")
            return SecureSession(handle)
        }
    }
}

/** Encrypted byte-stream adapter; inner WireFrame bytes and 64 KiB limit are unchanged. */
internal class SecureStreams private constructor(
    val input: InputStream,
    val output: OutputStream,
    private val session: SecureSession,
) : AutoCloseable {
    override fun close() = session.close()

    companion object {
        private val MAGIC = byteArrayOf(0x50, 0x43, 0x4c, 0x4e, 1)
        /** Only the Remote initiates. Never attempt plaintext if this handshake fails. */
        fun establish(rawIn: InputStream, rawOut: OutputStream, key: ByteArray, initiator: Boolean): SecureStreams {
            val session = SecureSession.create(key, initiator)
            val input = DataInputStream(rawIn)
            val output = DataOutputStream(rawOut)
            fun sendHandshake() {
                output.write(MAGIC)
                output.write(session.step(0, ByteArray(0), SecureSession.HANDSHAKE_BYTES))
                output.flush()
            }
            fun readHandshake() {
                val magic = ByteArray(MAGIC.size)
                input.readFully(magic)
                if (!magic.contentEquals(MAGIC)) throw IOException("Peer has not enabled secure Bluetooth")
                val message = ByteArray(SecureSession.HANDSHAKE_BYTES)
                input.readFully(message)
                session.step(1, message, 0)
            }
            try {
                if (initiator) { sendHandshake(); readHandshake() }
                else { readHandshake(); sendHandshake() }
                return SecureStreams(RecordInput(input, session), RecordOutput(output, session), session)
            } catch (e: Exception) {
                session.close()
                throw e
            }
        }
    }

    private class RecordInput(private val input: DataInputStream, private val session: SecureSession) : InputStream() {
        private var block = ByteArray(0)
        private var pos = 0
        private fun next(): Boolean {
            if (pos < block.size) return true
            block.fill(0)
            val first = input.read()
            if (first < 0) return false
            val second = input.read()
            if (second < 0) throw EOFException("Truncated secure record")
            val size = (first shl 8) or second
            if (size !in 17..SecureSession.MAX_RECORD) throw IOException("Invalid secure record size")
            val cipher = ByteArray(size)
            input.readFully(cipher)
            block = session.step(3, cipher, size - 16)
            pos = 0
            return true
        }
        override fun read(): Int = if (!next()) -1 else block[pos++].toInt() and 255
        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || offset > dst.size - length) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (!next()) return -1
            val n = minOf(length, block.size - pos)
            block.copyInto(dst, offset, pos, pos + n)
            pos += n
            return n
        }
        override fun close() { block.fill(0); session.close(); input.close() }
    }
    private class RecordOutput(private val output: DataOutputStream, private val session: SecureSession) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        @Synchronized override fun write(src: ByteArray, offset: Int, length: Int) {
            if (offset < 0 || length < 0 || offset > src.size - length) throw IndexOutOfBoundsException()
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val n = minOf(end - pos, SecureSession.MAX_PLAINTEXT)
                val plain = src.copyOfRange(pos, pos + n)
                val cipher = try { session.step(2, plain, n + 16) } finally { plain.fill(0) }
                output.writeShort(cipher.size)
                output.write(cipher)
                pos += n
            }
        }
        @Synchronized override fun flush() = output.flush()
        override fun close() { session.close(); output.close() }
    }
}
