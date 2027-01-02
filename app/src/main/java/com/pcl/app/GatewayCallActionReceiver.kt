package com.pcl.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Only our immutable, per-process pending notification can reach this receiver. */
internal class GatewayCallActionReceiver:BroadcastReceiver(){
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action!="com.pcl.app.LOCAL_CALL_ACTION"||
            intent.getStringExtra("epoch")!=GatewayInCallService.notificationEpoch)return
        GatewayInCallService.instance?.executeIncomingNotification(
            intent.getLongExtra("id",0),intent.getIntExtra("action",0))
    }
}
