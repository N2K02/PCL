package com.pcl.app
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeVoiceEngineTest {
    @Test fun actualRustCodecAndToneThroughJni() {
        if(System.getProperty("n2k02.native.required")=="true")assertTrue(NativeApp.AVAILABLE)
        assumeTrue(NativeApp.AVAILABLE)
        val input=ShortArray(9600)
        val output=ShortArray(input.size)
        val metrics=FloatArray(7)
        assertTrue(NativeApp.voiceTone(input))
        assertEquals(0,input.first().toInt())
        assertEquals(0,input.last().toInt())
        assertTrue(NativeApp.voiceLoopback(input,output,metrics))
        assertTrue(metrics.all{it.isFinite()})
        assertTrue(metrics[0]>0.05f&&metrics[1]<0.13f)
        assertTrue(metrics[3]>0.01f&&metrics[4]<=1f)
        assertTrue(metrics[6]>0f)
        assertTrue(output.any{it!=0.toShort()})
        assertFalse(NativeApp.voiceTone(ShortArray(319)))
        assertFalse(NativeApp.voiceLoopback(input,input,metrics))
        assertFalse(NativeApp.voiceLoopback(input,ShortArray(319),metrics))
        assertFalse(NativeApp.voiceLoopback(input,output,FloatArray(6)))
    }
}
