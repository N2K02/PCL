package com.pcl.app

import java.io.DataInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SecureStreamsTest {
    private fun requireNative() {
        if (System.getProperty("n2k02.native.required") == "true") assertTrue(NativeApp.AVAILABLE)
        assumeTrue(NativeApp.AVAILABLE)
    }
    @Test fun encryptedStreamsPreserveWireFramesInBothDirections() {
        requireNative()
        val aIn = PipedInputStream(200_000)
        val bIn = PipedInputStream(200_000)
        val aOut = PipedOutputStream(bIn)
        val bOut = PipedOutputStream(aIn)
        val pool = Executors.newFixedThreadPool(2)
        var a: SecureStreams? = null
        var b: SecureStreams? = null
        try {
            val key = ByteArray(32) { 7 }
            val af = pool.submit<SecureStreams> { SecureStreams.establish(aIn,aOut,key,true) }
            val bf = pool.submit<SecureStreams> { SecureStreams.establish(bIn,bOut,key,false) }
            a = af.get(10,TimeUnit.SECONDS)
            b = bf.get(10,TimeUnit.SECONDS)
            val writeA = FrameWriter(a.output)
            val readB = FrameReader(DataInputStream(b.input))
            val writeB = FrameWriter(b.output)
            val readA = FrameReader(DataInputStream(a.input))
            for (message in listOf("HELLO|remote|12","", "x".repeat(65536), "CONTACTS|" + "é".repeat(1000))) {
                val payload = WireFrame.encode(message)!!
                writeA.writeCmd(payload)
                readB.read()
                assertEquals(message,readB.command())
                writeB.writeCmd(payload)
                readA.read()
                assertEquals(message,readA.command())
            }
        } finally {
            a?.close(); b?.close()
            aIn.close(); bIn.close(); aOut.close(); bOut.close()
            pool.shutdownNow()
        }
    }

    @Test fun wrongKeyReplayTamperAndCloseFailClosed() {
        requireNative()
        fun pair(): Pair<SecureSession,SecureSession> {
            val a=SecureSession.create(ByteArray(32){5},true)
            val b=SecureSession.create(ByteArray(32){5},false)
            b.step(1,a.step(0,ByteArray(0),48),0)
            a.step(1,b.step(0,ByteArray(0),48),0)
            return a to b
        }
        SecureSession.create(ByteArray(32){1},true).use { a ->
            SecureSession.create(ByteArray(32){2},false).use { b ->
                assertThrows(IOException::class.java) { b.step(1,a.step(0,ByteArray(0),48),0) }
                assertThrows(IOException::class.java) { b.step(0,ByteArray(0),48) }
            }
        }
        for (tamper in listOf(false,true)) {
            val (a,b)=pair()
            a.use { sender -> b.use { receiver ->
                val payload="ANSWER|7|42".toByteArray()
                val ciphertext=sender.step(2,payload,payload.size+16)
                if (tamper) ciphertext[0]=(ciphertext[0].toInt() xor 1).toByte()
                else assertArrayEquals(payload,receiver.step(3,ciphertext,payload.size))
                assertThrows(IOException::class.java) { receiver.step(3,ciphertext,payload.size) }
                assertThrows(IOException::class.java) { receiver.step(3,ciphertext,payload.size) }
            } }
        }
    }
}
