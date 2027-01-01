package com.pcl.app

import android.annotation.SuppressLint
import android.content.Context
import android.telecom.TelecomManager

/** A failed or absent platform read is busy, not proof that a call is idle. */
internal object CallSafetyPolicy {
    @SuppressLint("MissingPermission")
    fun telecomBusy(context: Context): Boolean = runCatching {
        context.getSystemService(TelecomManager::class.java)?.isInCall ?: true
    }.getOrDefault(true)

    fun mayInstall(linkActive:Boolean, localCalls:Boolean, telecomBusy:Boolean?):Boolean =
        !linkActive && !localCalls && telecomBusy == false

    fun swapConfirmed(id:Long,before:Map<Long,Int>,after:Map<Long,Int>,conferences:Map<Long,Set<Long>>):Boolean {
        val peers=conferences[id] ?: before.keys
        val active=peers.filter{before[it]==1 && after[it]==2}
        val held=peers.filter{before[it]==2 && after[it]==1}
        return active.size==1 && held.size==1 && (id==active.single()||id==held.single()||
            conferences[id]?.let{active.single() in it && held.single() in it}==true)
    }

    fun conferenceConfirmed(id:Long,before:Map<Long,Set<Long>>,after:Map<Long,Set<Long>>):Boolean =
        after.any{(parent,members)-> members.size>=2 &&
            members !in before.values && (id==parent || id in members ||
                before[id]?.let{members.containsAll(it)}==true)}
}
