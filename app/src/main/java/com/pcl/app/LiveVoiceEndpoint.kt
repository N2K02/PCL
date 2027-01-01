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
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.telecom.TelecomManager
import java.io.Closeable
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal interface LiveVoiceEndpoint : Closeable {
    fun activate(): Boolean
    fun read(pcm: ShortArray): Boolean
    fun write(pcm: ShortArray): Boolean
    fun healthy(): Boolean
}

/** No microphone capture fallback on the Gateway. Only the platform cellular PCM endpoints. */
internal class GatewayVoiceEndpoint private constructor(
    private val api: IPclCellularAudio, private val fd: ParcelFileDescriptor, private val lease: Binder
) : LiveVoiceEndpoint {
    private val closed = AtomicBoolean(false)
    private val input = DataInputStream(FileInputStream(fd.fileDescriptor))
    private val output = FileOutputStream(fd.fileDescriptor)
    private val rx = ByteArray(640)
    private val tx = ByteArray(640)
    private val rxBuffer = ByteBuffer.wrap(rx).order(ByteOrder.LITTLE_ENDIAN)
    private val txBuffer = ByteBuffer.wrap(tx).order(ByteOrder.LITTLE_ENDIAN)
    override fun activate() = !closed.get() && api.activate()
    override fun read(pcm: ShortArray): Boolean {
        if (closed.get()) return false
        input.readFully(rx); rxBuffer.rewind()
        for (i in pcm.indices) pcm[i] = rxBuffer.short
        return !closed.get()
    }
    override fun write(pcm: ShortArray): Boolean {
        if (closed.get()) return false
        txBuffer.rewind(); pcm.forEach { txBuffer.putShort(it) }
        output.write(tx)
        return !closed.get()
    }
    override fun healthy() = !closed.get() && GatewayAudioAccess.get() === api && api.heartbeat()
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        runCatching { Os.shutdown(fd.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { fd.close() }
        runCatching { api.stop() }
    }
    companion object {
        fun prepare(): GatewayVoiceEndpoint {
            val api = GatewayAudioAccess.get() ?: error("No authorized cellular audio service")
            check(api.probe() == "Supported")
            val lease = Binder()
            val fd = api.prepare(lease) ?: error("Cellular PCM preparation failed")
            return try { GatewayVoiceEndpoint(api,fd,lease) } catch (e: Exception) {
                runCatching { fd.close() }; runCatching { api.stop() }; throw e
            }
        }
    }
}

@SuppressLint("MissingPermission")
internal class RemoteVoiceEndpoint private constructor(private val context: Context,
    private val audio: AudioManager, private val record: AudioRecord, private val track: AudioTrack
) : LiveVoiceEndpoint {
    private val closed = AtomicBoolean(false)
    private var modeRequested = false
    private fun localCall() = runCatching {
        context.getSystemService(TelecomManager::class.java)?.isInCall == true
    }.getOrDefault(false)
    override fun activate(): Boolean {
        if (closed.get() || localCall() || audio.mode != AudioManager.MODE_NORMAL) return false
        modeRequested = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        val until = SystemClock.elapsedRealtime()+900
        while(audio.mode != AudioManager.MODE_IN_COMMUNICATION && SystemClock.elapsedRealtime()<until) Thread.sleep(20)
        if(audio.mode != AudioManager.MODE_IN_COMMUNICATION)return false
        record.startRecording(); track.play()
        return record.recordingState==AudioRecord.RECORDSTATE_RECORDING && track.playState==AudioTrack.PLAYSTATE_PLAYING
    }
    override fun read(pcm:ShortArray):Boolean {
        var pos=0
        val until=SystemClock.elapsedRealtime()+300
        while(pos<pcm.size && !closed.get() && SystemClock.elapsedRealtime()<until){
            val n=record.read(pcm,pos,pcm.size-pos,AudioRecord.READ_NON_BLOCKING)
            if(n<0)return false
            if(n==0)Thread.sleep(3) else pos+=n
        }
        return pos==pcm.size
    }
    override fun write(pcm:ShortArray):Boolean {
        var pos=0
        val until=SystemClock.elapsedRealtime()+200
        while(pos<pcm.size && !closed.get() && SystemClock.elapsedRealtime()<until){
            val n=track.write(pcm,pos,pcm.size-pos,AudioTrack.WRITE_NON_BLOCKING)
            if(n<0)return false
            if(n==0)Thread.sleep(3) else pos+=n
        }
        return pos==pcm.size
    }
    override fun healthy() = !closed.get() && !localCall() &&
        audio.mode==AudioManager.MODE_IN_COMMUNICATION &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        record.recordingState==AudioRecord.RECORDSTATE_RECORDING && track.playState==AudioTrack.PLAYSTATE_PLAYING
    override fun close(){
        if(!closed.compareAndSet(false,true))return
        runCatching { record.stop() }; runCatching { track.stop() }
        runCatching { record.release() }; runCatching { track.release() }
        if(modeRequested)runCatching { audio.mode=AudioManager.MODE_NORMAL }
    }
    companion object {
        fun prepare(context: Context):RemoteVoiceEndpoint {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
            val audio=context.getSystemService(AudioManager::class.java)
            check(audio.mode==AudioManager.MODE_NORMAL)
            val rmin=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
            val tmin=AudioTrack.getMinBufferSize(16000,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
            check(rmin>0 && tmin>0)
            var record:AudioRecord?=null;var track:AudioTrack?=null
            try{
                val r=AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(maxOf(rmin,1280)).build()
                record=r
                val t=AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(maxOf(tmin,1280))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                track=t
                check(r.state==AudioRecord.STATE_INITIALIZED && t.state==AudioTrack.STATE_INITIALIZED)
                return RemoteVoiceEndpoint(context,audio,r,t)
            }catch(e:Exception){runCatching{record?.release()};runCatching{track?.release()};throw e}
        }
    }
}
