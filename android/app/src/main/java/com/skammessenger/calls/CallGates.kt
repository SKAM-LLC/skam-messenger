package com.skammessenger.calls

/** The pure rules of a one-to-one call (the native call logic, Kotlin port of public/js/calls.js, call-ice.js and
 * call-notifications.js; 2026-10-21). Clocks are monotonic milliseconds (SystemClock.elapsedRealtime on the phone) and
 * injected, so these run on the JVM (CallGatesTest). Nothing here touches the network, the engine or the screen. */
internal object CallTiming {
    /** How long an invite rings (the caller hangs up after it too). */
    const val RING_MS=45_000L
    /** An end of an outgoing call this close to its ring time's end is the other side's ring running out (NativeCallController). */
    const val UNANSWERED_END_MS=5_000L
    /** The person called pressed «Принять» and Android asks for the microphone first («answering»): the caller waits this
     * long from then instead of its ring's rest (emulators 2026-11-19: the system window outlasted the 45 s, the call was lost). */
    const val ANSWERING_MS=60_000L
    /** How long an ended call's id is remembered: its late paths and repeats are dropped. */
    const val RETIRE_MS=50_000L
    /** A replayed invite is refused outside the ring time plus this skew of the two phones' clocks (security review A1). */
    const val CLOCK_SKEW_MS=5*60_000L
    /** Lost connection: this long to come back before the call ends (point 60). */
    const val RECONNECT_GRACE_MS=30_000L
    const val RESTART_FIRST_MS=2_000L
    const val RESTART_EVERY_MS=5_000L
    const val RESTART_ANSWER_GAP_MS=2_000L
    private val REF=Regex("^[a-f0-9]{64}$")
    fun validRef(ref:String?)=ref!=null && REF.matches(ref)
    /** An invite's sealed send time (wall clock [now]): none (an older phone) passes; otherwise within the ring time. */
    fun inviteFresh(sentAt:Long?,now:Long):Boolean {
        if(sentAt==null)return true
        val age=now-sentAt
        return age>=-CLOCK_SKEW_MS && age<=RING_MS+CLOCK_SKEW_MS
    }
}

/** The system notice of an incoming call (the push or the queued invite): its [ref] (the encrypted invite's digest), the
 * server's [expiresAt] and the [remainingMs] it gave, received at [receivedAt] (monotonic). */
internal data class CallNotice(val ref:String,val expiresAt:Long,val remainingMs:Long,val receivedAt:Long?=null) {
    /** When it stops ringing (monotonic), or 0 when the notice is not a valid one. */
    fun deadline(now:Long):Long {
        if(!CallTiming.validRef(ref) || expiresAt<=0 || remainingMs<0 || remainingMs>CallTiming.RING_MS)return 0
        val at=receivedAt ?: now
        if(at<0 || at>now)return 0
        return at+remainingMs
    }
    fun live(now:Long)=deadline(now)>now
}

/** The call ids that ended (this phone's, or handled on another phone of the account): a late invite of one never rings. */
internal class EndedCalls(private val now:()->Long) {
    private val ended=LinkedHashMap<String,Long>()
    /** Whether [peer]'s call [callId] ended ([remember]: it ends now). A malformed id counts as ended. */
    @Synchronized fun ended(peer:String,callId:String?,remember:Boolean=false):Boolean {
        val t=now()
        ended.entries.removeAll { it.value<=t }
        if(callId==null || callId.length>128)return true
        val key="$peer:$callId"
        if(remember) {
            ended.remove(key);ended[key]=t+CallTiming.RETIRE_MS
            while(ended.size>128)ended.remove(ended.keys.first())
        }
        return ended.containsKey(key)
    }
}

/** One ICE path of the other side (sdpMid, line index, the candidate line). */
internal data class IcePath(val sdpMid:String?,val sdpMLineIndex:Int,val candidate:String)

/** Paths that came before the invite or before its remote description was set: bounded, kept per call, never carried to
 * another call (call-ice.js). */
internal class CallIceQueue(private val now:()->Long) {
    private class Bucket(val expiresAt:Long) { val entries=ArrayList<IcePath>();val seen=HashSet<IcePath>() }
    private val calls=LinkedHashMap<String,Bucket>()
    private val PEER=Regex("^[A-Za-z0-9_-]{43}$");private val ID=Regex("^[A-Za-z0-9_-]{1,128}$")
    private val MID=Regex("^[\\x20-\\x7e]{0,64}$");private val LINE=Regex("^[\\x20-\\x7e]{1,4096}$")
    private fun key(peer:String,callId:String?)=if(PEER.matches(peer) && callId!=null && ID.matches(callId))"$peer:$callId" else null
    private fun prune() { val t=now();calls.entries.removeAll { it.value.expiresAt<=t } }
    /** Keeps [path] of [peer]'s call [callId]; false when refused (malformed, a repeat, too many). */
    @Synchronized fun push(peer:String,callId:String?,path:IcePath):Boolean {
        prune()
        val key=key(peer,callId) ?: return false
        if(path.sdpMLineIndex !in 0..65535 || (path.sdpMid!=null && !MID.matches(path.sdpMid)) || !LINE.matches(path.candidate))return false
        val bucket=calls[key] ?: run {
            while(calls.size>=8)calls.remove(calls.keys.first())
            Bucket(now()+CallTiming.RETIRE_MS).also { calls[key]=it }
        }
        if(path in bucket.seen || bucket.entries.size>=128)return false
        bucket.seen.add(path);bucket.entries.add(path)
        return true
    }
    /** The kept paths of the call, once. */
    @Synchronized fun take(peer:String,callId:String?):List<IcePath> { prune();val k=key(peer,callId) ?: return emptyList();return calls.remove(k)?.entries ?: emptyList() }
    @Synchronized fun drop(peer:String,callId:String?) { key(peer,callId)?.let { calls.remove(it) } }
}

/** «Принять» / «Отклонить» pressed on the system notice before (or after) the invite reached the app: honoured once, only
 * for the call that notice belongs to and only while it still rings (call-notifications.js NativeCallAcceptGate). */
internal class CallNoticeGate(private val now:()->Long) {
    private data class Pending(val ref:String,val expiresAt:Long,val deadline:Long)
    private var pending:Pending?=null
    private val used=HashMap<String,Long>()
    private fun prune() { val t=now();used.entries.removeAll { it.value<=t };if((pending?.deadline ?: Long.MAX_VALUE)<=t)pending=null }
    /** The press arrived ([notice] without remainingMs: the full ring time). False when it is stale or used already. */
    @Synchronized fun request(ref:String,expiresAt:Long,remainingMs:Long?,receivedAt:Long?=null):Boolean {
        prune()
        val deadline=CallNotice(ref,expiresAt,remainingMs ?: CallTiming.RING_MS,receivedAt).deadline(now())
        if(deadline<=now() || used.containsKey(ref))return false
        val previous=pending
        pending=Pending(ref,expiresAt,if(previous?.ref==ref && previous.expiresAt==expiresAt)minOf(previous.deadline,deadline) else deadline)
        return true
    }
    /** Whether the waiting press belongs to this ringing incoming call (consumed if so). */
    @Synchronized fun take(ringingIn:Boolean,callRef:String?,callExpiresAt:Long?,callDeadline:Long?):Boolean {
        prune()
        val p=pending ?: return false
        if(!ringingIn || callRef!=p.ref || callExpiresAt!=p.expiresAt || callDeadline==null || callDeadline<=now())return false
        pending=null;used[p.ref]=now()+CallTiming.RETIRE_MS
        return true
    }
    /** The call of [ref] ended: a later press of its notice does nothing. */
    @Synchronized fun finish(ref:String?) {
        if(!CallTiming.validRef(ref))return
        prune()
        if(pending?.ref==ref)pending=null
        used[ref!!]=now()+CallTiming.RETIRE_MS
    }
}
