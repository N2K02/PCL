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

    fun swapConfirmed(id:Long,before:Map<Long,Int>,after:Map<Long,Int>,conferences:Set<Set<Long>>):Boolean {
        val peers=if(before[id]==1 || before[id]==2) before.keys else conferences.singleOrNull{ id in it }.orEmpty()
        // A conference parent may be the requested ID while its children
        // exchange active/held states. Require one unambiguous reversed pair.
        val active=peers.filter{before[it]==1 && after[it]==2}
        val held=peers.filter{before[it]==2 && after[it]==1}
        return active.size==1 && held.size==1 && (id==active.single()||id==held.single()||
            conferences.any{active.single() in it && held.single() in it})
    }

    fun conferenceConfirmed(id:Long,before:Set<Set<Long>>,after:Set<Set<Long>>):Boolean =
        after.any{it.size>=2 && it !in before && (id in it ||
            before.any{old->id in old && it.containsAll(old)})}
}
