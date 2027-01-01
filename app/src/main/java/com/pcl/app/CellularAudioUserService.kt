package com.pcl.app

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit Shizuku non-daemon service. Only the owning PCL UID may request a
 * narrowly scoped cellular PCM lease. No command execution, file/network access,
 * microphone fallback, or persistent audio. */
class CellularAudioUserService(context:Context):IPclCellularAudio.Stub(){
    private val appUid=context.applicationInfo.uid
    private val shell=runCatching{context.createPackageContext("com.android.shell",0)}.getOrNull()
    private val manager:AudioManager?=runCatching{shell?.getSystemService(AudioManager::class.java)}.getOrNull()
    private val redirectMode by lazy { AudioManager::class.java.getField("MODE_CALL_REDIRECT").getInt(null) }
    private var session:Session?=null
    private fun caller(){if(Binder.getCallingUid()!=appUid)throw SecurityException("Unauthorized audio client")}
    private inline fun <T> own(block:()->T):T{
        val token=Binder.clearCallingIdentity()
        return try{block()}finally{Binder.restoreCallingIdentity(token)}
    }
    private fun allowed(permission:String)=shell?.checkPermission(permission,Process.myPid(),Process.myUid())==PackageManager.PERMISSION_GRANTED
    private fun support():String{
        if(Build.VERSION.SDK_INT<33)return "Android 13 or newer required"
        if(Process.myUid()!=2000)return "An explicitly authorized Shizuku ADB shell is required"
        if(!allowed("android.permission.CALL_AUDIO_INTERCEPTION")||!allowed("android.permission.MODIFY_PHONE_STATE"))
            return "Android has not granted the required cellular audio permissions"
        val a=manager?:return "Android audio service unavailable"
        return try{
            val cls=AudioManager::class.java
            check(redirectMode != AudioManager.MODE_NORMAL && redirectMode != AudioManager.MODE_IN_CALL)
            cls.getMethod("getCallDownlinkExtractionAudioRecord",AudioFormat::class.java)
            cls.getMethod("getCallUplinkInjectionAudioTrack",AudioFormat::class.java)
            if(cls.getMethod("isPstnCallAudioInterceptable").invoke(a)==true)"Supported" else "Device does not expose PSTN audio interception"
        }catch(_:Exception){"Cellular audio system APIs unavailable"}
    }
    override fun probe():String{caller();return own{support()}}
    private fun format(input:Boolean)=AudioFormat.Builder().setSampleRate(16000)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(if(input)AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_OUT_MONO).build()

    @Synchronized override fun prepare(lease:IBinder):ParcelFileDescriptor?{
        caller()
        return own{
            if(session!=null||support()!="Supported")return@own null
            val a=manager?:return@own null
            if(a.mode!=AudioManager.MODE_IN_CALL)return@own null
            var record:AudioRecord?=null;var track:AudioTrack?=null
            var pair:Array<ParcelFileDescriptor>?=null
            try{
                val rec=AudioManager::class.java.getMethod("getCallDownlinkExtractionAudioRecord",AudioFormat::class.java)
                    .invoke(a,format(true)) as AudioRecord
                record=rec
                val trk=AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack",AudioFormat::class.java)
                    .invoke(a,format(false)) as AudioTrack
                track=trk
                check(rec.state==AudioRecord.STATE_INITIALIZED&&trk.state==AudioTrack.STATE_INITIALIZED)
                val fds=ParcelFileDescriptor.createSocketPair();pair=fds
                val opened=Session(a,rec,trk,fds[0],lease)
                lease.linkToDeath(opened.death,0)
                session=opened
                opened.watch()
                fds[1]
            }catch(_:Exception){
                record?.let{runCatching{it.release()}}
                track?.let{runCatching{it.release()}}
                pair?.forEach{runCatching{it.close()}}
                null
            }
        }
    }
    @Synchronized override fun activate():Boolean{
        caller()
        return own{
            val s=session?:return@own false
            if(!s.activate()){stopOwned(s);false}else true
        }
    }
    @Synchronized override fun heartbeat():Boolean{
        caller()
        return own{
            val s=session?:return@own false
            if(s.closed.get())false else {s.deadline=SystemClock.elapsedRealtime()+3500;true}
        }
    }
    @Synchronized override fun stop(){caller();own{session?.let{stopOwned(it)}}}
    @Synchronized override fun destroy(){
        if(Binder.getCallingUid() !in setOf(appUid,0,2000))throw SecurityException("Unauthorized")
        own{session?.let{stopOwned(it)}}
        Process.killProcess(Process.myPid())
    }
    @Synchronized private fun stopOwned(s:Session){
        if(session!==s)return
        session=null
        s.close()
    }
    private inner class Session(val audio:AudioManager,val record:AudioRecord,val track:AudioTrack,
        val fd:ParcelFileDescriptor,val lease:IBinder){
        val closed=AtomicBoolean(false)
        @Volatile var deadline=SystemClock.elapsedRealtime()+8000
        @Volatile private var active=false
        @Volatile private var modeRequested=false
        val death=IBinder.DeathRecipient{stopOwned(this)}
        private fun valid()=!closed.get()&&SystemClock.elapsedRealtime()<deadline&&
            (!active||audio.mode==redirectMode)
        fun watch(){Thread({
            try{while(valid())Thread.sleep(250)}catch(_:Exception){}
            stopOwned(this)
        },"pcl-cell-watchdog").start()}
        fun activate():Boolean{
            if(closed.get()||active||!valid()||audio.mode!=AudioManager.MODE_IN_CALL)return false
            return try{
                // Both PCM endpoints already exist and the peer has prepared.
                // Request platform call redirection, not speaker/microphone loopback.
                modeRequested=true
                audio.mode=redirectMode
                val until=SystemClock.elapsedRealtime()+900
                while(audio.mode!=redirectMode&&SystemClock.elapsedRealtime()<until)Thread.sleep(25)
                check(audio.mode==redirectMode)
                record.startRecording();track.play()
                check(record.recordingState==AudioRecord.RECORDSTATE_RECORDING&&track.playState==AudioTrack.PLAYSTATE_PLAYING)
                deadline=SystemClock.elapsedRealtime()+3500;active=true
                Thread({runCatching{downlink()};stopOwned(this)},"pcl-cell-rx").start()
                Thread({runCatching{uplink()};stopOwned(this)},"pcl-cell-tx").start()
                true
            }catch(_:Exception){false}
        }
        private fun downlink(){
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val output=FileOutputStream(fd.fileDescriptor)
            val pcm=ShortArray(320);val bytes=ByteArray(640)
            val buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            try{
                var pos=0
                while(valid()){
                    val n=record.read(pcm,pos,320-pos,AudioRecord.READ_NON_BLOCKING)
                    if(n<0)break
                    if(n==0){Thread.sleep(3);continue}
                    pos+=n
                    if(pos==320){buffer.clear();for(v in pcm)buffer.putShort(v);output.write(bytes);pos=0}
                }
            }finally{pcm.fill(0);bytes.fill(0)}
        }
        private fun uplink(){
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val input=DataInputStream(FileInputStream(fd.fileDescriptor))
            val bytes=ByteArray(640);val pcm=ShortArray(320)
            val buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            try{
                while(valid()){
                    input.readFully(bytes);buffer.clear();for(i in pcm.indices)pcm[i]=buffer.short
                    var pos=0;val until=SystemClock.elapsedRealtime()+100
                    while(pos<320&&valid()&&SystemClock.elapsedRealtime()<until){
                        val n=track.write(pcm,pos,320-pos,AudioTrack.WRITE_NON_BLOCKING)
                        if(n<0)return
                        if(n==0)Thread.sleep(3) else pos+=n
                    }
                    if(pos!=320)return
                }
            }finally{pcm.fill(0);bytes.fill(0)}
        }
        fun close(){
            if(!closed.compareAndSet(false,true))return
            active=false
            runCatching{Os.shutdown(fd.fileDescriptor,OsConstants.SHUT_RDWR)}
            runCatching{fd.close()}
            runCatching{record.stop()};runCatching{track.stop()}
            if(modeRequested)runCatching{audio.mode=AudioManager.MODE_NORMAL} // relinquish only this process's mode owner
            runCatching{record.release()};runCatching{track.release()}
            runCatching{lease.unlinkToDeath(death,0)}
        }
    }
}
