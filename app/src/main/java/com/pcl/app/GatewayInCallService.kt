package com.pcl.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.PhoneAccountSuggestion
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyManager
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow

/** Opt-in default-dialer bridge. Android owns Call objects; Rust authorizes remote actions. */
@Suppress("DEPRECATION")
internal class GatewayInCallService : InCallService() {
    private data class Entry(val id:Long,val callback:Call.Callback)
    private val entries=IdentityHashMap<Call,Entry>()
    private val main=Handler(Looper.getMainLooper())
    private var tone:Call?=null
    private var toneOwner:Any?=null
    private val stopTone=Runnable{stopDtmf()}
    private val nm get()=getSystemService(NotificationManager::class.java)
    private var lastRing=false
    private var previous=emptyList<AdvancedCall>()
    private var pendingRemote:Pending?=null
    private data class Pending(val owner:Any,val id:Long,val action:Int,val before:List<AdvancedCall>,
        val graphBefore:Map<Long,Int>,val conferencesBefore:Map<Long,Set<Long>>,val reply:(String)->Unit)
    private val expire=Runnable{finishPending("Not confirmed by Telecom")}
    companion object {
        private val ids=AtomicLong(0)
        private val revisions=AtomicLong(0)
        private const val CHANNEL_RING="pcl_local_incoming_v1"
        private const val CHANNEL_CALL="pcl_local_ongoing_v1"
        private const val NOTIFICATION=810
        internal val notificationEpoch=UUID.randomUUID().toString()
        @Volatile var instance:GatewayInCallService?=null
            private set
        val local=MutableStateFlow<List<LocalCall>>(emptyList())
        val audio=MutableStateFlow<CallAudioState?>(null)
        // Published before the snapshot. Zero is never eligible for remote PCM.
        @Volatile var voiceCallId=0L
            private set
        @Volatile var snapshot=AdvancedSnapshot(1,emptyList())
            private set
        fun isDefault(context:Context):Boolean=runCatching{
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage==context.packageName
        }.getOrDefault(false)
    }
    data class AccountChoice(val handle:PhoneAccountHandle,val label:String)
    data class LocalCall(val id:Long,val name:String,val state:Int,val mask:Int,val label:String,
        val choosingAccount:Boolean=false,val accounts:List<AccountChoice> = emptyList())

    @SuppressLint("MissingPermission")
    private fun accountChoices(c:Call):List<AccountChoice> {
        if(c.state!=Call.STATE_SELECT_PHONE_ACCOUNT)return emptyList()
        return runCatching {
            val extras=c.details.extras
            val suggested=if(Build.VERSION.SDK_INT>=29)
                extras?.getParcelableArrayList<PhoneAccountSuggestion>(Call.EXTRA_SUGGESTED_PHONE_ACCOUNTS)
                    .orEmpty().map{it.phoneAccountHandle}
                else emptyList()
            val handles=(suggested.ifEmpty{
                extras?.getParcelableArrayList<PhoneAccountHandle>(Call.AVAILABLE_PHONE_ACCOUNTS).orEmpty()
            }).distinct().take(16)
            val telecom=getSystemService(TelecomManager::class.java)?:return emptyList()
            handles.mapIndexedNotNull{index,handle->
                val account=telecom.getPhoneAccount(handle)?:return@mapIndexedNotNull null
                if(!account.isEnabled)return@mapIndexedNotNull null
                AccountChoice(handle,account.label?.toString()?.take(80)?.takeIf{it.isNotBlank()}
                    ?: "Phone account ${index+1}")
            }
        }.getOrDefault(emptyList())
    }
    fun selectLocalAccount(id:Long,handle:PhoneAccountHandle):Boolean {
        if(!isDefault(this))return false
        val c=entries.entries.firstOrNull{it.value.id==id}?.key?:return false
        if(c.state!=Call.STATE_SELECT_PHONE_ACCOUNT||accountChoices(c).none{it.handle==handle})return false
        return runCatching{c.phoneAccountSelected(handle,false);true}.getOrDefault(false)
    }
    private fun graphStates():Map<Long,Int> = entries.entries.associate{it.value.id to state(it.key)}
    private fun conferenceMembers():Map<Long,Set<Long>> = entries.entries.mapNotNull{(c,e)->
        if(c.children.size<2)return@mapNotNull null
        val ids=c.children.mapNotNull{entries[it]?.id}.toSet()
        ids.takeIf{it.size==c.children.size}?.let{e.id to it}
    }.toMap()

    override fun onCreate(){
        super.onCreate()
        instance=this
        voiceCallId=0L
        snapshot=AdvancedSnapshot(revisions.incrementAndGet(),emptyList())
        nm.createNotificationChannel(NotificationChannel(CHANNEL_RING,"Local incoming calls",NotificationManager.IMPORTANCE_HIGH).apply{setSound(null,null)})
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CALL,"Local ongoing calls",NotificationManager.IMPORTANCE_LOW))
        Hub.service?.publishAdvancedCalls()
    }
    private fun state(c:Call):Int=when(c.state){
        Call.STATE_ACTIVE->1;Call.STATE_HOLDING->2;Call.STATE_RINGING->3
        Call.STATE_DIALING,Call.STATE_CONNECTING,Call.STATE_SELECT_PHONE_ACCOUNT,Call.STATE_NEW->4
        else->0
    }
    @SuppressLint("MissingPermission")
    private fun simEligible(c:Call):Boolean=runCatching{
        val d=c.details
        if(c.state==Call.STATE_SELECT_PHONE_ACCOUNT)return false
        if(d.hasProperty(Call.Details.PROPERTY_SELF_MANAGED)||d.hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL)||
            d.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE)||
            (Build.VERSION.SDK_INT>=29&&d.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)))return false
        val account=d.accountHandle?:return false
        val telecom=getSystemService(TelecomManager::class.java)?:return false
        if(telecom.getPhoneAccount(account)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)!=true)return false
        // A conference may have no dialable handle; verify every child instead.
        if(c.children.isNotEmpty())return c.children.size<=8&&c.children.all{it!==c&&it.children.isEmpty()&&simEligible(it)}
        val handle=d.handle?:return false
        if(handle.scheme!="tel")return false
        val number=handle.schemeSpecificPart?.takeIf{it.isNotBlank()}?:return false
        if(Build.VERSION.SDK_INT>=29) getSystemService(TelephonyManager::class.java)?.isEmergencyNumber(number)==false
        else !android.telephony.PhoneNumberUtils.isEmergencyNumber(number)
    }.getOrDefault(false)

    private fun peers(c:Call,remote:Boolean):List<Call> = entries.keys.filter{
        it!==c&&it.parent==null&&it.details.accountHandle!=null&&it.details.accountHandle==c.details.accountHandle&&
            (!remote||simEligible(it))
    }
    private fun conferencePeer(c:Call,remote:Boolean):Call?=
        c.conferenceableCalls.filter{it in peers(c,remote)&&state(it) in 1..2}.singleOrNull()
    private fun capabilities(c:Call,remote:Boolean):Int {
        val d=c.details
        return (if(d.can(Call.Details.CAPABILITY_HOLD))1 else 0) or
            (if(d.can(Call.Details.CAPABILITY_MERGE_CONFERENCE))2 else 0) or
            (if(d.can(Call.Details.CAPABILITY_SWAP_CONFERENCE))4 else 0) or
            (if(conferencePeer(c,remote)!=null)8 else 0) or
            (if(peers(c,remote).count{state(it)==1}==1)16 else 0)
    }
    private fun remoteMask(c:Call):Int=AdvancedCallPolicy.mask(state(c),capabilities(c,true),
        isDefault(this)&&c.parent==null&&simEligible(c))
    private fun localMask(c:Call):Int {
        // Basic local call UI must remain functional even if optional native code fails.
        val s=state(c)
        val basic=if(s==3)96 else if(s!=0)32 else 0
        return basic or AdvancedCallPolicy.mask(s,capabilities(c,false),true)
    }
    override fun onCallAdded(call:Call){
        super.onCallAdded(call)
        if(entries.containsKey(call))return
        val cb=object:Call.Callback(){
            override fun onStateChanged(c:Call,state:Int){if(tone===c&&state!=Call.STATE_ACTIVE)stopDtmf();publish()}
            override fun onDetailsChanged(c:Call,details:Call.Details){publish()}
            override fun onConferenceableCallsChanged(c:Call,conferenceableCalls:MutableList<Call>){publish()}
            override fun onChildrenChanged(c:Call,children:MutableList<Call>){publish()}
            override fun onParentChanged(c:Call,parent:Call?){publish()}
        }
        entries[call]=Entry(ids.incrementAndGet(),cb)
        call.registerCallback(cb,main)
        publish()
    }
    override fun onCallRemoved(call:Call){
        if(tone===call)stopDtmf()
        entries.remove(call)?.let{call.unregisterCallback(it.callback)}
        publish()
        super.onCallRemoved(call)
    }
    override fun onCallAudioStateChanged(state:CallAudioState){audio.value=state}
    override fun onBringToForeground(showDialpad:Boolean){
        if(isDefault(this))runCatching{startActivity(Intent(this,GatewayInCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))}
    }
    fun setLocalMute(value:Boolean){if(isDefault(this))runCatching{setMuted(value)}}
    fun setLocalRoute(route:Int){if(isDefault(this)&&(audio.value?.supportedRouteMask?.and(route)?:0)!=0)runCatching{setAudioRoute(route)}}

    private fun publish(){
        val ordered=entries.entries.filter{it.key.parent==null&&state(it.key)!=0}.sortedBy{it.value.id}
        local.value=ordered.map{(c,e)->
            val d=c.details
            val name=d.callerDisplayName?.takeIf{it.isNotBlank()}?:d.handle?.schemeSpecificPart?:"Unknown caller"
            val selecting=c.state==Call.STATE_SELECT_PHONE_ACCOUNT
            val label=if(selecting)"Choose SIM / phone account" else if(c.children.isNotEmpty())"Conference" else AdvancedCall(e.id,state(c),0).label
            LocalCall(e.id,name,state(c),localMask(c),label,selecting,accountChoices(c))
        }
        // If any top-level call is non-SIM, unknown, emergency, or there are
        // too many calls, do not offer remote operations for an ambiguous graph.
        val remote=if(ordered.size<=8&&ordered.all{simEligible(it.key)}&&isDefault(this))
            ordered.map{(c,e)->AdvancedCall(e.id,state(c),remoteMask(c))} else emptyList()
        // Do not infer PCM eligibility from the filtered remote list. Include
        // unknown/transitional calls, conference children and actual Telecom list.
        val single=entries.keys.singleOrNull()
        val voiceId=if(single!=null && LiveVoicePolicy.graphEligible(
            state(single),entries.size,isDefault(this)&&simEligible(single),
            calls.size==1&&calls.singleOrNull()===single&&single.parent==null&&single.children.isEmpty()&&
                !single.details.hasProperty(Call.Details.PROPERTY_CONFERENCE)
        )) entries[single]?.id?:0L else 0L
        val voiceChanged=voiceCallId!=voiceId
        voiceCallId=voiceId
        if(remote!=previous||voiceChanged){
            previous=remote
            snapshot=AdvancedSnapshot(revisions.incrementAndGet(),remote)
            Hub.service?.publishAdvancedCalls()
        }
        // Child state changes may confirm a swap even when top-level wire rows stay unchanged.
        val p=pendingRemote
        if(p!=null){
                val before=p.before.firstOrNull{it.id==p.id}
                val after=remote.firstOrNull{it.id==p.id}
                val confirmed=when(p.action){
                    AdvancedCallPolicy.HOLD->after?.state==2
                    AdvancedCallPolicy.RESUME->after?.state==1&&before?.state==2
                    AdvancedCallPolicy.SWAP->CallSafetyPolicy.swapConfirmed(p.id,p.graphBefore,graphStates(),
                        p.conferencesBefore)
                    AdvancedCallPolicy.ANSWER->after?.state==1
                    AdvancedCallPolicy.END->after==null&&entries.values.none{it.id==p.id}
                    // Conference creation is confirmed by the changed Telecom call graph,
                    // not by the void invocation returning.
                    AdvancedCallPolicy.CONFERENCE->CallSafetyPolicy.conferenceConfirmed(
                        p.id,p.conferencesBefore,conferenceMembers())
                    else->false
                }
                if(confirmed)finishPending("Confirmed by Telecom")
        }
        notifyLocal()
        Hub.notifyUi()
    }
    private fun notifyLocal(){
        val all=local.value
        if(all.isEmpty()||!isDefault(this)){nm.cancel(NOTIFICATION);lastRing=false;return}
        val ringing=all.any{it.state==3}
        val intent=PendingIntent.getActivity(this,810,Intent(this,GatewayInCallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n=Notification.Builder(this,if(ringing)CHANNEL_RING else CHANNEL_CALL)
            .setSmallIcon(com.pcl.app.R.drawable.ic_stat_app).setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle(if(ringing)"Incoming phone call" else "Ongoing phone call")
            .setContentText("Open PCL phone controls").setContentIntent(intent)
            .setOngoing(true).setOnlyAlertOnce(!ringing||lastRing)
        if(ringing){
            n.setFullScreenIntent(intent,true)
            val call=all.firstOrNull{it.state==3}
            if(call!=null){
                fun action(which:Int):PendingIntent{
                    val command=Intent(this,GatewayCallActionReceiver::class.java)
                        .setAction("com.pcl.app.LOCAL_CALL_ACTION")
                        .setData(android.net.Uri.parse("pcl-call://action/$notificationEpoch/${call.id}/$which"))
                        .putExtra("epoch",notificationEpoch).putExtra("id",call.id).putExtra("action",which)
                    return PendingIntent.getBroadcast(this,which,command,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                }
                n.addAction(Notification.Action.Builder(null,"Answer",action(AdvancedCallPolicy.ANSWER)).build())
                n.addAction(Notification.Action.Builder(null,"Decline",action(AdvancedCallPolicy.END)).build())
            }
        }
        if(ringing!=lastRing)nm.cancel(NOTIFICATION)
        lastRing=ringing
        runCatching{nm.notify(NOTIFICATION,n.build())}
    }
    private fun stopDtmf(){
        main.removeCallbacks(stopTone)
        tone?.let{runCatching{it.stopDtmfTone()}}
        tone=null;toneOwner=null
    }
    private fun finishPending(result:String){
        main.removeCallbacks(expire)
        val p=pendingRemote;pendingRemote=null;p?.reply?.invoke(result)
    }
    fun cancelRemote(owner:Any){
        if(toneOwner===owner)stopDtmf()
        if(pendingRemote?.owner===owner)finishPending("Link closed")
    }
    fun executeRemote(owner:Any,revision:Long,id:Long,action:Int,digit:String,reply:(String)->Unit){
        if(!isDefault(this)||action !in setOf(1,2,4,8,16,32,64)||revision!=snapshot.revision||pendingRemote!=null){reply("Call changed or request pending");return}
        val call=entries.entries.firstOrNull{it.value.id==id}?.key
        if(call==null||entries.keys.any{it.parent==null&&state(it)!=0&&!simEligible(it)}||snapshot.calls.none{it.id==id&&it.state==state(call)}||remoteMask(call) and action==0){reply("Unavailable for this call");return}
        if(action==AdvancedCallPolicy.DTMF){
            reply(if(execute(call,action,digit,owner))"Tone requested" else "Tone unavailable")
            return
        }
        pendingRemote=Pending(owner,id,action,snapshot.calls,graphStates(),conferenceMembers(),reply)
        if(!execute(call,action,digit,owner))finishPending("Telecom rejected request")
        else if(pendingRemote!=null)main.postDelayed(expire,5000)
    }
    fun executeIncomingNotification(id:Long,action:Int):Boolean {
        val call=entries.entries.firstOrNull{it.value.id==id}?.key?:return false
        if(call.state!=Call.STATE_RINGING||action !in setOf(AdvancedCallPolicy.ANSWER,AdvancedCallPolicy.END))return false
        return executeLocal(id,action)
    }
    fun executeLocal(id:Long,action:Int,digit:String=""):Boolean{
        if(!isDefault(this))return false
        val c=entries.entries.firstOrNull{it.value.id==id}?.key?:return false
        if(localMask(c) and action==0)return false
        return execute(c,action,digit,null)
    }
    private fun execute(c:Call,action:Int,digit:String,owner:Any?):Boolean=runCatching{
        when(action){
            AdvancedCallPolicy.HOLD->c.hold()
            AdvancedCallPolicy.RESUME->c.unhold()
            AdvancedCallPolicy.SWAP->if(state(c)==2)c.unhold() else c.swapConference()
            AdvancedCallPolicy.CONFERENCE->{
                if(c.details.can(Call.Details.CAPABILITY_MERGE_CONFERENCE))c.mergeConference()
                else c.conference(conferencePeer(c,owner!=null)?:return false)
            }
            AdvancedCallPolicy.END->if(state(c)==3)c.reject(false,null) else c.disconnect()
            AdvancedCallPolicy.ANSWER->c.answer(VideoProfile.STATE_AUDIO_ONLY)
            AdvancedCallPolicy.DTMF->{
                if(!AdvancedCallPolicy.digit(digit)||state(c)!=1||tone!=null)return false
                c.playDtmfTone(digit[0]);tone=c;toneOwner=owner;main.postDelayed(stopTone,140)
            }
            else->return false
        }
        true
    }.getOrDefault(false)
    override fun onDestroy(){
        stopDtmf();finishPending("Telecom disconnected")
        entries.forEach{(call,e)->call.unregisterCallback(e.callback)};entries.clear()
        if(instance===this){
            instance=null;voiceCallId=0L;local.value=emptyList();audio.value=null
            snapshot=AdvancedSnapshot(revisions.incrementAndGet(),emptyList())
            Hub.service?.publishAdvancedCalls()
        }
        nm.cancel(NOTIFICATION)
        super.onDestroy()
    }
}
