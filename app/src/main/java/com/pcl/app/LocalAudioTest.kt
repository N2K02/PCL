package com.pcl.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.telecom.TelecomManager
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10

/** Explicit foreground-only local diagnostics. No captured audio is saved or sent to the peer. */
internal class LocalAudioTest(private val context:Context, private val microphone:Boolean,
    private val result:(String)->Unit) {
    private val cancelled=AtomicBoolean(false)
    private val audio=context.getSystemService(AudioManager::class.java)
    fun cancel(){cancelled.set(true)}
    fun start(){Thread({
        val message=try {
            if(!NativeApp.AVAILABLE) "Rust audio engine unavailable"
            else if(!safe()) "Audio test unavailable during an active call or communication session"
            else if(microphone) mic() else speaker()
        }catch(_:Exception){"Audio test unavailable on this device"}
        result(if(cancelled.get()) "Audio test cancelled" else message)
    },"pcl-audio-test").start()}

    @SuppressLint("MissingPermission")
    private fun safe():Boolean {
        if(cancelled.get()||audio?.mode!=AudioManager.MODE_NORMAL)return false
        if(Hub.service?.callState?.let{it!=LinkService.CALL_IDLE}==true)return false
        if(context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)==PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(TelecomManager::class.java)?.isInCall==true)return false
        return true
    }

    private fun codec(input:ShortArray,output:ShortArray):FloatArray? {
        val metrics=FloatArray(7)
        val ok=try {NativeApp.voiceLoopback(input,output,metrics)}catch(_:LinkageError){false}
        return metrics.takeIf{ok&&it.all(Float::isFinite)}
    }

    @SuppressLint("MissingPermission")
    private fun mic():String {
        if(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
            return "Microphone permission not granted"
        val count=32_000
        val pcm=ShortArray(count)
        val decoded=ShortArray(count)
        val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        if(min<=0)return "16 kHz microphone capture unavailable"
        var record:AudioRecord?=null
        try{
            val capture=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min,4096)).build()
            record=capture
            if(capture.state!=AudioRecord.STATE_INITIALIZED||!safe())return "Microphone unavailable"
            capture.startRecording()
            if(capture.recordingState!=AudioRecord.RECORDSTATE_RECORDING)return "Microphone did not start"
            var pos=0
            val deadline=SystemClock.elapsedRealtime()+4000
            while(pos<count&&safe()&&SystemClock.elapsedRealtime()<deadline){
                val n=capture.read(pcm,pos,count-pos,AudioRecord.READ_NON_BLOCKING)
                if(n<0)return "Microphone read failed"
                if(n==0)Thread.sleep(10) else pos+=n
            }
            // Release the microphone before doing any codec work.
            capture.stop();capture.release();record=null
            if(!safe())return "Audio test stopped because a call or audio session started"
            if(pos!=count)return "Microphone test timed out"
            val m=codec(pcm,decoded)?:return "Rust voice codec test failed"
            if(m[0]<0.0001f)return "No microphone signal detected; check Android microphone access"
            return String.format(Locale.ROOT,
                "Input %.1f dBFS · processed %.1f dBFS · peak %.0f%% · clipped %.0f samples · Opus %.1f kbps",
                20*log10(m[0].coerceAtLeast(0.000001f)),20*log10(m[3].coerceAtLeast(0.000001f)),
                m[1]*100,m[2],m[6])
        }finally{
            record?.let{runCatching{it.stop()};it.release()}
            pcm.fill(0);decoded.fill(0)
        }
    }

    private fun speaker():String {
        if(audio?.isMusicActive==true)return "Pause other media before testing the audio output"
        val pcm=ShortArray(9600)
        val decoded=ShortArray(pcm.size)
        var track:AudioTrack?=null
        try{
            val generated=try{NativeApp.voiceTone(pcm)}catch(_:LinkageError){false}
            if(!generated)return "Rust test tone unavailable"
            val metrics=codec(pcm,decoded)?:return "Rust voice codec test failed"
            if(!safe())return "Audio test stopped"
            val output=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(decoded.size*2).build()
            track=output
            if(output.state!=AudioTrack.STATE_INITIALIZED||output.write(decoded,0,decoded.size)!=decoded.size)
                return "Audio output unavailable"
            if(!safe())return "Audio test stopped"
            output.setVolume(0.35f)
            output.play()
            val deadline=SystemClock.elapsedRealtime()+2000
            while(output.playbackHeadPosition<decoded.size&&safe()&&SystemClock.elapsedRealtime()<deadline)Thread.sleep(20)
            if(!safe())return "Audio test stopped because a call or audio session started"
            if(output.playbackHeadPosition<decoded.size)return "Audio output test timed out"
            return String.format(Locale.ROOT,"Played a Rust-encoded test tone on the current media route · Opus %.1f kbps",metrics[6])
        }finally{
            track?.let{runCatching{it.stop()};it.release()}
            pcm.fill(0);decoded.fill(0)
        }
    }
}
