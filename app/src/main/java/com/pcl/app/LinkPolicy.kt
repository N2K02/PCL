package com.pcl.app

/** Android retains socket ownership; Rust decides bounded timing and scheduling. */
internal class LinkPolicy(private val nativeEnabled: Boolean = true) {
    private fun native(op:Int,a:Long,b:Long=0,c:Long=0,d:Long=0):Long? {
        if(!nativeEnabled || !NativeApp.AVAILABLE)return null
        return try { NativeApp.linkPolicy(op,a,b,c,d).takeIf { it>=0 } } catch (_:LinkageError){null}
    }
    fun nextDelay(previous:Long, reset:Boolean):Long =
        native(0,previous,if(reset)1L else 0L) ?: if(reset)3000L else
            (previous.coerceIn(3000L,30000L)*2).coerceAtMost(30000L)
    fun batchSize(queued:Int):Int = native(2,queued.toLong())?.toInt() ?: if(queued==0)2 else 1
    fun roundTrip(expected:Long,received:Long,started:Long,now:Long):Long? {
        if(expected<=0 || received!=expected || started<0 || now<started || now-started>=5000)return null
        return native(1,expected,received,started,now) ?: (now-started)
    }
    fun replyAllowed(now:Long,last:Long):Boolean =
        native(3,now,last)?.let { it==1L } ?: (now>=last && last>=0 && now-last>=1000)
}

/** One outstanding manual probe per exact Bluetooth session; no background polling. */
internal class LinkHealth(private val policy:LinkPolicy=LinkPolicy()) {
    private var sequence=0L
    private var pending=0L
    private var started=0L
    private var lastReply:Long?=null
    private var status="Not tested"
    @Synchronized fun begin(now:Long):Long? {
        if(now<0 || pending!=0L || sequence==Long.MAX_VALUE)return null
        pending=++sequence
        started=now
        status="Testing…"
        return pending
    }
    @Synchronized fun complete(id:Long,now:Long):Boolean {
        val elapsed=policy.roundTrip(pending,id,started,now) ?: return false
        pending=0L
        status="Peer responded in ${elapsed} ms"
        return true
    }
    @Synchronized fun expire(id:Long,now:Long):Boolean {
        if(pending==0L || id!=pending || now<started || now-started<5000)return false
        pending=0L
        status="No response within 5 seconds"
        return true
    }
    @Synchronized fun allowReply(id:Long,now:Long):Boolean {
        if(id<=0||now<0||lastReply?.let{!policy.replyAllowed(now,it)}==true)return false
        lastReply=now
        return true
    }
    @Synchronized fun testing():Boolean=pending!=0L
    @Synchronized fun description():String=status
}
