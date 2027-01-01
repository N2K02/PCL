package com.pcl.app

/** No managed fallback for advanced authorization: native policy is mandatory. */
internal object AdvancedCallPolicy {
    const val HOLD=1
    const val RESUME=2
    const val SWAP=4
    const val CONFERENCE=8
    const val DTMF=16
    const val END=32
    const val ANSWER=64
    const val ALL=127
    fun mask(state:Int,caps:Int,eligible:Boolean):Int =
        if(!NativeApp.AVAILABLE)0 else try {
            NativeApp.advancedPolicy(0,state,caps,if(eligible)1 else 0,0).takeIf{it in 0..ALL}?:0
        }catch(_:LinkageError){0}
    fun digit(value:String):Boolean =
        value.length==1&&NativeApp.AVAILABLE&&try{NativeApp.advancedPolicy(2,0,0,0,value[0].code)==1}catch(_:LinkageError){false}
}
internal data class AdvancedCall(val id:Long,val state:Int,val mask:Int) {
    val label:String get()=when(state){1->"Active";2->"On hold";3->"Incoming";4->"Dialing";else->"Unavailable"}
    fun allows(action:Int):Boolean=action in setOf(1,2,4,8,16,32,64)&&mask and action!=0
}
internal data class AdvancedSnapshot(val revision:Long,val calls:List<AdvancedCall>) {
    fun wire():String=calls.joinToString(";"){"${it.id},${it.state},${it.mask}"}
    companion object {
        fun parse(revision:String,body:String):AdvancedSnapshot? {
            val rev=revision.toLongOrNull()?.takeIf{it>0}?:return null
            if(body.length>512)return null
            if(body.isEmpty())return AdvancedSnapshot(rev,emptyList())
            val rows=body.split(";")
            if(rows.size>8)return null
            val calls=rows.map{row->
                val parts=row.split(",");if(parts.size!=3)return null
                val id=parts[0].toLongOrNull()?.takeIf{it>0}?:return null
                val state=parts[1].toIntOrNull()?.takeIf{it in 1..4}?:return null
                val mask=parts[2].toIntOrNull()?.takeIf{it in 0..AdvancedCallPolicy.ALL}?:return null
                AdvancedCall(id,state,mask)
            }
            if(calls.map{it.id}.toSet().size!=calls.size)return null
            return AdvancedSnapshot(rev,calls)
        }
    }
}

/** Per-socket state and one outstanding command. IDs are never reused on a socket. */
internal class AdvancedSession {
    data class Request(val sequence:Long,val revision:Long,val id:Long,val action:Int,val digit:String)
    @Volatile var snapshot=AdvancedSnapshot(0,emptyList())
        private set
    @Volatile var status=""
        private set
    private var sequence=0L
    private var accepted=0L
    private var pending=0L
    @Synchronized fun update(value:AdvancedSnapshot):Boolean{
        if(value.revision<=snapshot.revision)return false
        snapshot=value;return true
    }
    @Synchronized fun begin(id:Long,action:Int,digit:String):Request?{
        if(pending!=0L||sequence==Long.MAX_VALUE||snapshot.calls.none{it.id==id&&it.allows(action)})return null
        if(if(action==AdvancedCallPolicy.DTMF)!AdvancedCallPolicy.digit(digit) else digit.isNotEmpty())return null
        pending=++sequence
        status="Waiting for Telecom confirmation…"
        return Request(pending,snapshot.revision,id,action,digit)
    }
    @Synchronized fun busy():Boolean=pending!=0L
    @Synchronized fun accept(sequence:Long):Boolean{
        if(sequence<=accepted)return false
        accepted=sequence;return true
    }
    @Synchronized fun finish(sequence:Long,result:String):Boolean{
        if(sequence<=0||pending!=sequence)return false
        pending=0;status=result;return true
    }
}
