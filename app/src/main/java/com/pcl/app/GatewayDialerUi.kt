package com.pcl.app

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.TelecomManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.n2k02.theme.N2K02Theme

internal object GatewayDialerRole {
    fun request(activity:ComponentActivity) {
        if(GatewayInCallService.isDefault(activity))return
        val intent=if(Build.VERSION.SDK_INT>=29){
            val manager=activity.getSystemService(RoleManager::class.java)?:return
            if(!manager.isRoleAvailable(RoleManager.ROLE_DIALER))return
            manager.createRequestRoleIntent(RoleManager.ROLE_DIALER)
        }else Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
            .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME,activity.packageName)
        activity.startActivityForResult(intent,93)
    }
}

/** ACTION_DIAL never places an external intent's number without a local tap. */
class GatewayDialActivity:ComponentActivity(){
    private var number by mutableStateOf("")
    private var status by mutableStateOf("")
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        readDial(intent)
        setContent{N2K02Theme{
            Column(Modifier.fillMaxSize().padding(18.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text("Phone · PCL",style=MaterialTheme.typography.titleLarge)
                OutlinedTextField(value=number,onValueChange={number=it.take(80)},label={Text("Phone number")},singleLine=true,
                    modifier=Modifier.fillMaxWidth())
                DialDigits{if(number.length<80)number+=it}
                Button(onClick={
                    val n=number.trim()
                    if(n.isNotBlank()&&n.all{it in "0123456789+*# ,;()-"}){
                        try{
                            getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel",n,null),Bundle())
                            finish()
                        }catch(_:Exception){status="Android could not place this call"}
                    }else status="Enter a valid phone number"
                },enabled=number.isNotBlank(),modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){
                    Icon(Icons.Default.Call,null);Text("Call")
                }
                if(status.isNotEmpty())Text(status,color=MaterialTheme.colorScheme.error)
                Text("Emergency calls use Android Telecom and the device's emergency dialer.",
                    style=MaterialTheme.typography.bodySmall)
                TextButton(onClick={finish()}){Text("Close")}
            }
        }}
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);readDial(intent)}
    private fun readDial(intent:Intent){
        if(intent.action==Intent.ACTION_DIAL&&intent.data?.scheme=="tel")
            number=intent.data?.schemeSpecificPart.orEmpty().take(80)
    }
}

/** Local in-call UI remains available even when the Bluetooth companion is stopped. */
@Suppress("DEPRECATION")
class GatewayInCallActivity:ComponentActivity(){
    override fun onResume(){super.onResume();LiveVoiceVisibility.gateway=true;Hub.notifyUi()}
    override fun onWindowFocusChanged(hasFocus:Boolean){
        super.onWindowFocusChanged(hasFocus)
        Hub.service?.liveVoice?.validate()
    }
    override fun onPause(){LiveVoiceVisibility.gateway=false;Hub.service?.liveVoice?.validate();super.onPause()}
    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        if(Build.VERSION.SDK_INT>=27)setShowWhenLocked(true)
        else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        setContent{N2K02Theme{
            val calls by GatewayInCallService.local.collectAsState()
            val audio by GatewayInCallService.audio.collectAsState()
            var error by remember{mutableStateOf("")}
            LaunchedEffect(calls){if(calls.isEmpty())finish()}
            Column(Modifier.fillMaxSize().padding(18.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text("Phone call · PCL",style=MaterialTheme.typography.titleLarge)
                calls.forEach{c->
                    ElevatedCard(Modifier.fillMaxWidth()){
                        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                            Text(c.name,style=MaterialTheme.typography.titleMedium)
                            Text(c.label)
                            if(c.choosingAccount){
                                if(c.accounts.isEmpty())Text("No phone account is available. Cancel the call and try again.")
                                c.accounts.forEach{account->
                                    OutlinedButton(onClick={
                                        if(GatewayInCallService.instance?.selectLocalAccount(c.id,account.handle)!=true)
                                            error="Phone account is no longer available"
                                        else error=""
                                    },modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text(account.label)}
                                }
                            }
                            AdvancedActions(c.mask){action,digit->
                                if(GatewayInCallService.instance?.executeLocal(c.id,action,digit)!=true)
                                    error="Action unavailable for the current call"
                                else error=""
                            }
                        }
                    }
                }
                audio?.let{a->
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        OutlinedButton(onClick={GatewayInCallService.instance?.setLocalMute(!a.isMuted)}){
                            Text(if(a.isMuted)"Unmute" else "Mute")
                        }
                        OutlinedButton(onClick={startActivity(Intent(this@GatewayInCallActivity,GatewayDialActivity::class.java))}){
                            Text("Add call")
                        }
                    }
                    for((route,label) in listOf(CallAudioState.ROUTE_EARPIECE to "Earpiece",
                        CallAudioState.ROUTE_SPEAKER to "Speaker",CallAudioState.ROUTE_BLUETOOTH to "Bluetooth",
                        CallAudioState.ROUTE_WIRED_HEADSET to "Wired headset")){
                        if(a.supportedRouteMask and route!=0)OutlinedButton(onClick={GatewayInCallService.instance?.setLocalRoute(route)},
                            enabled=a.route!=route,modifier=Modifier.fillMaxWidth()){Text(label)}
                    }
                }
                val access by GatewayAudioAccess.status.collectAsState()
                val voice = Hub.service?.liveVoice
                if (voice != null && calls.size == 1 && calls[0].state == 1 && LiveVoicePolicy.unlocked(this@GatewayInCallActivity)) {
                    val voiceStatus by voice.status.collectAsState()
                    Text("Live call audio · experimental",style=MaterialTheme.typography.titleMedium)
                    Text(access,style=MaterialTheme.typography.bodySmall)
                    Text(voiceStatus,style=MaterialTheme.typography.bodySmall)
                    Text("Allow only for this call. Both phones must keep their call screens open.",style=MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick={GatewayAudioAccess.authorize(this@GatewayInCallActivity)},enabled=!voice.busy(),
                        modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text("Check cellular audio access")}
                    OutlinedButton(onClick={voice.allowGateway()},enabled=access=="Supported"&&voice.canStart(),
                        modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text("Allow remote audio for this call")}
                    TextButton(onClick={voice.stop()}){Text("Return audio to Gateway / cancel consent")}
                }
                if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
                TextButton(onClick={finish()}){Text("Back to phone")}
            }
        }}
    }
}

@Composable internal fun AdvancedActions(mask:Int,enabled:Boolean=true,onAction:(Int,String)->Unit){
    var keypad by remember{mutableStateOf(false)}
    val choices=listOf(AdvancedCallPolicy.ANSWER to "Answer",AdvancedCallPolicy.END to "End / decline",
        AdvancedCallPolicy.HOLD to "Hold",AdvancedCallPolicy.RESUME to "Resume",
        AdvancedCallPolicy.SWAP to "Swap",AdvancedCallPolicy.CONFERENCE to "Conference")
    choices.filter{mask and it.first!=0}.chunked(2).forEach{row->
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            row.forEach{(action,label)->
                OutlinedButton(onClick={onAction(action,"")},enabled=enabled,
                    modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text(label)}
            }
        }
    }
    if(mask and AdvancedCallPolicy.DTMF!=0){
        OutlinedButton(onClick={keypad=!keypad},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){
            Text(if(keypad)"Hide DTMF keypad" else "DTMF keypad")
        }
        if(keypad)DialDigits(enabled){onAction(AdvancedCallPolicy.DTMF,it)}
    }
}
@Composable private fun DialDigits(enabled:Boolean=true,onDigit:(String)->Unit){
    for(row in listOf("123","456","789","*0#"))Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
        row.forEach{digit->OutlinedButton(onClick={onDigit(digit.toString())},enabled=enabled,
            modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text(digit.toString())}}
    }
}
@Composable internal fun RemoteAdvancedCalls(snapshot:AdvancedSnapshot,status:String,busy:Boolean,onAction:(Long,Int,String)->Unit){
    if(snapshot.calls.isEmpty())return
    Text("Advanced SIM controls",style=MaterialTheme.typography.titleMedium)
    snapshot.calls.forEachIndexed{index,call->
        ElevatedCard(Modifier.fillMaxWidth()){
            Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                Text("Call ${index+1} · ${call.label}",style=MaterialTheme.typography.titleSmall)
                AdvancedActions(call.mask,!busy){action,digit->onAction(call.id,action,digit)}
            }
        }
    }
    if(status.isNotBlank())Text(status,style=MaterialTheme.typography.bodySmall)
}
