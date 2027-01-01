package com.pcl.app

import android.content.Context
import android.app.KeyguardManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

internal object LiveVoiceVisibility {
    @Volatile var remote = false
    @Volatile var gateway = false
}

internal object LiveVoicePolicy {
    // Keep production call redirection off until the real two-phone acceptance
    // test has been completed. The Rust codec and synthetic diagnostics remain.
    const val LIVE_CALL_AUDIO_VERIFIED = false
    fun singleActive(snapshot: AdvancedSnapshot): Long? =
        snapshot.calls.singleOrNull()?.takeIf { it.state == 1 && it.mask != 0 }?.id
    fun matches(snapshot: AdvancedSnapshot, id: Long): Boolean = id > 0 && singleActive(snapshot) == id
    fun matches(snapshot:AdvancedSnapshot,id:Long,revision:Long):Boolean =
        revision>0 && snapshot.revision==revision && matches(snapshot,id)
    fun graphEligible(state:Int,count:Int,eligible:Boolean,topologySafe:Boolean):Boolean =
        NativeApp.AVAILABLE && try {
            NativeApp.advancedPolicy(3,state,count,if(eligible)1 else 0,if(topologySafe)1 else 0)==1
        } catch(_:LinkageError){false} catch(_:SecurityException){false}
    fun unlocked(context:Context):Boolean = runCatching {
        val k=context.getSystemService(KeyguardManager::class.java)?:return false
        !k.isDeviceLocked && !k.isKeyguardLocked
    }.getOrDefault(false)
    fun consentMatches(id: Long, allowed: Long, expires: Long, now: Long): Boolean =
        id > 0 && id == allowed && now >= 0 && now < expires
    fun consentMatches(id:Long,revision:Long,allowed:Long,allowedRevision:Long,expires:Long,now:Long):Boolean =
        revision>0 && revision==allowedRevision && consentMatches(id,allowed,expires,now)
}

/** One native stream per call. No JNI call can race with destruction. */
internal class NativeVoiceStream(lease:Long): AutoCloseable {
    private var handle = if(NativeApp.AVAILABLE) NativeApp.voiceStreamNew(lease) else 0L
    init { check(handle != 0L) }
    @Synchronized fun encode(pcm:ShortArray, out:ByteArray):Int =
        if(handle==0L)-1 else NativeApp.voiceStreamEncode(handle,pcm,out)
    @Synchronized fun push(packet:ByteArray):Boolean =
        handle!=0L && NativeApp.voiceStreamPush(handle,packet)
    @Synchronized fun render(out:ShortArray):Int =
        if(handle==0L)-1 else NativeApp.voiceStreamRender(handle,out)
    @Synchronized override fun close(){
        if(handle!=0L){NativeApp.voiceStreamClose(handle);handle=0}
    }
}

/** Main-thread control state machine; separate PCM threads, one serialized endpoint lifecycle.
 * A remote offer is accepted only after a local per-call tap. Neither endpoint captures
 * samples until both have prepared, and the Gateway redirects only after Remote activation.
 */
internal class LiveVoiceController(
    private val context:Context,
    private val owner:()->FrameWriter?,
    private val gateway:()->Boolean,
    private val snapshot:()->AdvancedSnapshot,
    private val control:(FrameWriter,Array<out String>)->Unit,
    private val frame:(FrameWriter,Long,ByteArray)->Unit
) {
    private val main=Handler(Looper.getMainLooper())
    private val lifecycle=Executors.newSingleThreadExecutor()
    val status=MutableStateFlow("Audio stays on Gateway")
    private val random=SecureRandom()
    private var allowedOwner:FrameWriter?=null
    private var allowedId=0L
    private var allowedRevision=0L
    private var expires=0L
    @Volatile private var closing=false
    @Volatile private var current:Session?=null
    private class Session(val owner:FrameWriter,val lease:Long,val id:Long,val revision:Long,val gateway:Boolean,val stream:NativeVoiceStream){
        val stopped=AtomicBoolean(false)
        @Volatile var stage=0
        @Volatile var endpoint:LiveVoiceEndpoint?=null
        @Volatile var lastPacket=0L
    }
    private fun visible(g:Boolean)=if(g)LiveVoiceVisibility.gateway else LiveVoiceVisibility.remote
    private fun allowed(s:Session):Boolean = !s.stopped.get() && current===s &&
        owner()===s.owner && visible(s.gateway) && LiveVoicePolicy.matches(snapshot(),s.id,s.revision) &&
        (!s.gateway || GatewayInCallService.voiceCallId==s.id)
    private fun message(text:String){status.value=text;Hub.notifyUi()}
    fun canStart():Boolean {
        if(!LiveVoicePolicy.LIVE_CALL_AUDIO_VERIFIED)return false
        val snap=snapshot()
        val id=LiveVoicePolicy.singleActive(snap)?:return false
        return NativeApp.AVAILABLE && owner()!=null && snap.revision>0 &&
            (!gateway() || GatewayInCallService.voiceCallId==id) &&
            visible(gateway()) && LiveVoicePolicy.unlocked(context) && current==null && !closing
    }
    fun busy():Boolean=current!=null || closing
    fun allowGateway(){
        if(!gateway()||!canStart()||GatewayAudioAccess.get()==null||
            GatewayAudioAccess.status.value!="Supported"){message("Check Gateway cellular audio access first");return}
        val snap=snapshot()
        val id=LiveVoicePolicy.singleActive(snap)?:return
        if(snap.revision<=0 || GatewayInCallService.voiceCallId!=id || !LiveVoicePolicy.unlocked(context))return
        allowedOwner=owner()?:return
        allowedId=id
        allowedRevision=snap.revision
        expires=SystemClock.elapsedRealtime()+60_000
        message("Remote audio allowed for this call · 60 seconds")
        val deadline=expires
        main.postDelayed({
            if(expires==deadline && current==null){allowedOwner=null;allowedId=0;allowedRevision=0;expires=0;message("Audio consent expired")}
        },60_000)
    }
    fun requestRemote(){
        if(gateway()||!canStart())return
        val w=owner()?:return
        val snap=snapshot()
        val id=LiveVoicePolicy.singleActive(snap)?:return
        val lease=(random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1)
        val s=create(w,lease,id,snap.revision,false)?:return
        prepare(s){
            s.stage=1
            control(w,arrayOf("VOICE_OFFER",lease.toString(),id.toString(),snap.revision.toString()))
        }
    }
    private fun create(w:FrameWriter,lease:Long,id:Long,revision:Long,g:Boolean):Session?{
        if(current!=null||closing)return null
        val stream=try{NativeVoiceStream(lease)}catch(_:Throwable){message("Rust audio engine unavailable");return null}
        val s=Session(w,lease,id,revision,g,stream)
        current=s;message("Preparing encrypted call audio…")
        main.postDelayed({if(current===s&&s.stage!=5)stop("Audio setup timed out")},12_000)
        return s
    }
    private fun prepare(s:Session,ready:()->Unit){
        lifecycle.execute {
            val endpoint=runCatching {
                check(allowed(s)&&LiveVoicePolicy.unlocked(context))
                if(s.gateway)GatewayVoiceEndpoint.prepare() else RemoteVoiceEndpoint.prepare(context)
            }.getOrNull()
            // Publish on this executor before posting; stop() also closes on this executor.
            s.endpoint=endpoint
            main.post {
                if(current!==s)return@post
                if(endpoint==null||!allowed(s)||!LiveVoicePolicy.unlocked(context)){stop("Audio endpoint unavailable");return@post}
                ready()
            }
        }
    }
    private fun activate(s:Session,ready:()->Unit){
        lifecycle.execute{
            val success=runCatching{allowed(s)&&LiveVoicePolicy.unlocked(context)&&s.endpoint?.activate()==true}.getOrDefault(false)
            main.post{
                if(current!==s)return@post
                if(!success||!allowed(s)||!LiveVoicePolicy.unlocked(context)){stop("Android rejected audio redirection");return@post}
                ready()
            }
        }
    }
    fun onControl(w:FrameWriter,p:List<String>){
        if(owner()!==w)return
        val lease=p.getOrNull(1)?.toLongOrNull()?.takeIf{it>0}?:return
        if(p[0]=="VOICE_OFFER"){
            if(!gateway()||p.size!=4)return
            val id=p[2].toLongOrNull()?:return
            val revision=p[3].toLongOrNull()?:return
            val now=SystemClock.elapsedRealtime()
            val snap=snapshot()
            if(!canStart()||snap.revision!=revision||!LiveVoicePolicy.matches(snap,id)||
                allowedOwner!==w||!LiveVoicePolicy.consentMatches(id,revision,allowedId,allowedRevision,expires,now)||
                GatewayAudioAccess.status.value!="Supported"){
                control(w,arrayOf("VOICE_STOP",lease.toString(),"Gateway consent or audio access required"));return
            }
            allowedOwner=null;allowedId=0;allowedRevision=0;expires=0
            val s=create(w,lease,id,revision,true)?:return
            prepare(s){s.stage=2;control(w,arrayOf("VOICE_READY",lease.toString()))}
            return
        }
        val s=current?.takeIf{it.owner===w&&it.lease==lease}?:return
        if(p[0]=="VOICE_STOP"&&p.size==3){stop("Audio stopped by peer",false);return}
        if(p.size!=2||!allowed(s)||!LiveVoicePolicy.unlocked(context)){stop("Call audio no longer available");return}
        when(p[0]){
            "VOICE_READY"->if(!s.gateway&&s.stage==1){
                s.stage=3
                activate(s){s.stage=4;control(w,arrayOf("VOICE_GO",lease.toString()))}
            }
            "VOICE_GO"->if(s.gateway&&s.stage==2){
                s.stage=3
                activate(s){
                    s.stage=5;control(w,arrayOf("VOICE_ACTIVE",lease.toString()));runAudio(s)
                }
            }
            "VOICE_ACTIVE"->if(!s.gateway&&s.stage==4){s.stage=5;runAudio(s)}
        }
    }
    fun receive(w:FrameWriter,p:List<String>){
        if(p.size!=3||p[2].length !in 20..1720)return
        val lease=p[1].toLongOrNull()?:return
        val s=current?.takeIf{it.owner===w&&it.lease==lease&&it.stage>=4}?:return
        if(!allowed(s))return
        val packet=runCatching{Base64.decode(p[2],Base64.NO_WRAP)}.getOrNull()?:return
        if(packet.size !in 13..1288)return
        if(runCatching{s.stream.push(packet)}.getOrDefault(false))s.lastPacket=SystemClock.elapsedRealtime()
    }
    fun owns(w:FrameWriter,lease:Long):Boolean=
        current?.let{it.owner===w&&it.lease==lease&&it.stage==5&&allowed(it)}==true
    private fun runAudio(s:Session){
        val endpoint=s.endpoint?:run{stop("Audio endpoint lost");return}
        s.lastPacket=SystemClock.elapsedRealtime()
        message("Encrypted live call audio · experimental")
        fun failure(){main.post{if(current===s)stop("Audio interrupted · returned to Gateway")}}
        Thread({
            val pcm=ShortArray(320);val buffer=ByteArray(1288)
            try{
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                while(allowed(s)){
                    if(!endpoint.read(pcm))break
                    val n=s.stream.encode(pcm,buffer)
                    if(n !in 13..1288)break
                    frame(s.owner,s.lease,buffer.copyOf(n))
                }
            }catch(_:Throwable){}finally{pcm.fill(0);failure()}
        },"pcl-voice-capture").start()
        Thread({
            val pcm=ShortArray(320)
            try{
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                var next=SystemClock.elapsedRealtime()
                while(allowed(s)){
                    val delay=next-SystemClock.elapsedRealtime()
                    if(delay>0)Thread.sleep(delay)
                    if(!allowed(s)||s.stream.render(pcm)<0||!endpoint.write(pcm))break
                    next=maxOf(next+20,SystemClock.elapsedRealtime())
                }
            }catch(_:Throwable){}finally{pcm.fill(0);failure()}
        },"pcl-voice-render").start()
        Thread({
            try{
                while(allowed(s)){
                    if(!LiveVoicePolicy.unlocked(context)||(s.gateway&&!GatewayInCallService.isDefault(context))||!endpoint.healthy()||SystemClock.elapsedRealtime()-s.lastPacket>3500)break
                    Thread.sleep(800)
                }
            }catch(_:Throwable){}finally{failure()}
        },"pcl-voice-watchdog").start()
    }
    fun validate(){
        if(allowedId!=0L && (!visible(true)||!LiveVoicePolicy.unlocked(context)||
            GatewayInCallService.voiceCallId!=allowedId||!LiveVoicePolicy.matches(snapshot(),allowedId,allowedRevision)||owner()!==allowedOwner)){
            allowedOwner=null;allowedId=0;allowedRevision=0;expires=0;message("Audio consent cleared")
        }
        current?.let{if(!allowed(it)||!LiveVoicePolicy.unlocked(context))stop("Call or link changed · audio stays on Gateway")}
    }
    fun disconnected(w:FrameWriter){if(current?.owner===w)stop("Link disconnected",false);if(allowedOwner===w){allowedOwner=null;allowedId=0;allowedRevision=0;expires=0}}
    fun stop(reason:String="Audio returned to Gateway",notify:Boolean=true){
        allowedOwner=null;allowedId=0;allowedRevision=0;expires=0
        val s=current
        if(s==null){message(reason);return}
        current=null;s.stopped.set(true);closing=true
        if(notify)control(s.owner,arrayOf("VOICE_STOP",s.lease.toString(),"Stopped"))
        message(reason)
        lifecycle.execute{
            runCatching{s.endpoint?.close()}
            runCatching{s.stream.close()}
            main.post{closing=false;Hub.notifyUi()}
        }
    }
    fun destroy(){stop("Link stopped");lifecycle.shutdown()}
}
