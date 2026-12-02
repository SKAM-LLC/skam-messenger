package com.skammessenger.calls

import org.json.JSONArray
import org.json.JSONObject

/** What the native call logic needs from the rest of the app (NativeTextPlugin; the page while it still owns these: the
 * sealed signal channel, privacy and blocks, sounds, the app lock and the chat record). Every callback comes on Main. */
internal interface CallHost {
    val me:String
    fun current():Boolean
    /** Seals [signal] for [peer] and sends it over the server relay ([wake]: an invite wakes an offline phone by push);
     * [done]: whether the server took it ([queued]: the person was offline). */
    fun send(peer:String,signal:JSONObject,wake:Boolean,done:(Result<Boolean>)->Unit)
    /** {allowed, incomingOk, voice, name, relay} for [peer] (relay: not an added contact - the call goes through the TURN
     * relay only), or null when it cannot be told now. */
    fun context(peer:String,done:(JSONObject?)->Unit)
    /** STUN and this hour's TURN pass ([] when the server did not answer in time). */
    fun iceServers(done:(JSONArray)->Unit)
    fun requestMic(done:(Boolean)->Unit)
    /** The incoming call rings (the page's ring and its system notice, which keep «Не беспокоить» and a muted chat). */
    fun ring(peer:String,name:String,on:Boolean)
    /** "reconnect", "reconnect-stop", "reconnected", "dropped". */
    fun tone(kind:String)
    /** The app lock steps aside for the call card only (calls.js callLockBypassed) and comes back after it. */
    fun lockBypass(on:Boolean)
    /** The caller's record of the call in the chat (v2: sendNativeCallRecord). */
    fun record(peer:String,callId:String,outcome:String,durationMs:Long?)
    /** This phone's
     * own line of a call it was called on - kept here only, never sent; the caller's record of the same call folds into it. */
    fun trace(peer:String,callId:String,outcome:String,durationMs:Long?) {}
    /** The ringing call's name learned late (a caller who is not a contact: the server's card); [ref]: its system notice. */
    fun callerNamed(ref:String?,name:String) {}
    /** Nobody answered an outgoing call: the next step is offered ([name]: the call's own name of the person). */
    fun noAnswer(peer:String,name:String)
    /** A caller who is not a contact yet: the chat appears, the name is asked. */
    fun touch(peer:String)
    /** The page's view of this call (its other screens refuse a voice channel, a block ends it): null when none. */
    fun state(call:JSONObject?)
    /** Whether the server connection is up now (an ICE restart offer is not made while it cannot be carried). */
    fun online():Boolean=true
    fun toast(text:String,error:Boolean=false)
    fun text(key:Text):String
    fun log(kind:String,text:String) {}
    enum class Text { CALLING,INCOMING,LOST,ENDED,REJECTED,BUSY,NO_MIC,FAILED,ACTIVE_ALREADY,VOICE_FIRST,UNAVAILABLE,UNKNOWN,
        ACCEPT,REJECT,HANGUP,CANCEL,SPEAKER,MIC,ANSWERING }
}

/** The one-to-one voice call natively (2026-10-21, Kotlin port of public/js/calls.js; off until the owner's two-phone run):
 * the same protocol and rules - invite/accept/reject/busy/end/handled, ICE paths sent and kept, the ICE restart after a
 * network change, the 30 s reconnect grace, the 45 s ring, several phones of one account. Main thread only. */
internal class NativeCallController(private val host:CallHost,private val engine:CallMedia,
                                    private val main:CallScheduler=MainScheduler(),
                                    /** Monotonic milliseconds (the ring and grace times). */
                                    private val clock:()->Long={ android.os.SystemClock.elapsedRealtime() },
                                    /** The wall clock (sentAt, the talk's start). */
                                    private val wall:()->Long={ System.currentTimeMillis() }) {
    enum class Direction { OUT,IN }
    enum class Status { RINGING,ACTIVE }
    inner class Call(val peer:String,val callId:String,val direction:Direction) {
        var status=Status.RINGING
        var name=""
        /** Through the TURN relay only (the context's relay: a person who is not an added contact). */
        var relay=false
        var offerSdp:String?=null;var offerType:String?=null
        var noticeRef:String?=null;var noticeExpiresAt:Long?=null;var noticeDeadline:Long?=null
        var accepting=false;var iceReady=false;var holdIce=false
        var restartId:String?=null;var restartBusy:String?=null;var answeredRestartId:String?=null;var lastRestartAt:Long?=null
        var restartSeen:String?=null;var restartAnsweredAt:Long?=null;val restartIdsSeen=LinkedHashSet<String>()
        var reconnecting=false;var muted=false;var speakerOn=false;var startedAt=0L;var minimized=false
        var lockBypassed=false
        /** When this phone's own ring time began (an outgoing call: when the server took the invite). */
        var ringingSince:Long?=null
        /** An outgoing call: the person called said «answering» once (the ring time was stretched then). */
        var answering=false
        val timeout=Runnable { if(call===this && status==Status.RINGING)end(true,"timeout") }
    }
    private val ended=EndedCalls(clock)
    private val ice=CallIceQueue(clock)
    private val acceptGate=CallNoticeGate(clock)
    private val declineGate=CallNoticeGate(clock)
    private val thisPhone=java.security.SecureRandom().let { r -> ByteArray(8).also { r.nextBytes(it) } }.joinToString("") { "%02x".format(it) }
    private var myPaths=ArrayList<JSONObject>()
    private var restartTimer:Runnable?=null
    private var reconnectTimer:Runnable?=null
    var call:Call?=null; private set
    /** Told whenever what the screen shows may have changed. */
    var changed:()->Unit={}

    init {
        engine.listen(object:CallMediaEvents {
            override fun iceCandidate(sdpMid:String?,sdpMLineIndex:Int,candidate:String?) { main.post { onOwnPath(sdpMid,sdpMLineIndex,candidate ?: return@post) } }
            override fun connectionState(state:String?) { main.post { onConnection(state.orEmpty().uppercase()) } }
            override fun acceptRequested() { main.post { consumeNoticePress(accept=true) } }
            override fun declineRequested() { main.post { consumeNoticePress(accept=false) } }
        })
    }
    fun close() { engine.listen(null);call?.let { teardown("account-boundary") } }

    private fun signal(peer:String,body:JSONObject,wake:Boolean=false,done:(Result<Boolean>)->Unit={}) =
        host.send(peer,body.put("call",true),wake,done)
    private fun newId()=java.lang.Long.toString(wall(),36)+java.lang.Long.toString(java.security.SecureRandom().nextLong().ushr(16),36).take(6)
    private fun hex8()=java.security.SecureRandom().let { r -> ByteArray(8).also { r.nextBytes(it) } }.joinToString("") { "%02x".format(it) }

    // ---------- the caller ----------
    fun start(peer:String) {
        if(!host.current())return
        if(call!=null)return host.toast(host.text(CallHost.Text.ACTIVE_ALREADY),true)
        host.context(peer) { ctx ->
            if(ctx==null || ctx.optBoolean("allowed")!=true)return@context host.toast(host.text(CallHost.Text.UNAVAILABLE),true)
            if(ctx.optBoolean("voice"))return@context host.toast(host.text(CallHost.Text.VOICE_FIRST),true)
            if(call!=null)return@context host.toast(host.text(CallHost.Text.ACTIVE_ALREADY),true)
            val c=Call(peer,newId(),Direction.OUT).also { it.name=ctx.optString("name");it.relay=ctx.optBoolean("relay") }
            call=c;myPaths=ArrayList();publish()
            host.log("ЗВОНОК","исходящий: набираю")
            host.iceServers { servers -> if(call!==c)return@iceServers
                withMic(c) { engine.startAsCaller(servers,c.relay) { r -> main.post { if(call!==c)return@post
                    r.onFailure { e -> fail(c,e) }.onSuccess { offer ->
                        host.log("ЗВОНОК","движок применил адресов: ${offer.iceApplied}, ретрансляция: ${offer.relayApplied}")
                        signal(peer,JSONObject().put("kind","invite").put("callId",c.callId).put("sdp",offer.sdp).put("sdpType",offer.type)
                            .put("sentAt",wall()),wake=true) { sent -> if(call!==c)return@signal
                            sent.onFailure { e -> host.toast(e.message ?: host.text(CallHost.Text.FAILED),true);engine.hangup();call=null;publish()
                                // It may still go out late (a slow reconnect): the person called never rings for this dead call.
                                ended.ended(peer,c.callId,true);signal(peer,JSONObject().put("kind","end").put("callId",c.callId)) }
                            .onSuccess { queued -> host.log("ЗВОНОК","приглашение отправлено"+if(queued)" (собеседник офлайн, будим)" else "")
                                c.ringingSince=clock();main.postDelayed(c.timeout,CallTiming.RING_MS) } }
                    } } } }
            }
        }
    }
    /** An outgoing call still ringing whose end came in the last seconds of its ring time: the other side's ring ran out. */
    private fun unansweredEnd(c:Call):Boolean { val since=c.ringingSince ?: return false
        return clock()-since>=CallTiming.RING_MS-CallTiming.UNANSWERED_END_MS }
    private fun withMic(c:Call,go:()->Unit) {
        if(engine.micAllowed())return go()
        host.requestMic { ok -> if(call!==c)return@requestMic
            if(ok)go() else { host.toast(host.text(CallHost.Text.NO_MIC),true);if(c.direction==Direction.IN)reject() else { engine.hangup();call=null;publish() } } }
    }
    private fun fail(c:Call,e:Throwable) {
        host.log("ОШИБКА","звонок не начался: ${e.message}")
        host.toast(if((e.message ?: "").contains("mic"))host.text(CallHost.Text.NO_MIC) else host.text(CallHost.Text.FAILED),true)
        engine.hangup();if(call===c) { call=null;publish() }
    }

    // ---------- signals ----------
    /** A decrypted call signal from [peer] ([notice]: the system notice of an invite, its remaining time from now). */
    fun onSignal(peer:String,data:JSONObject,notice:CallNotice?) {
        if(!host.current())return
        val kind=data.optString("kind");val callId=data.optString("callId").takeIf { data.opt("callId") is String }
        if(peer==host.me) { if(kind=="handled")handledElsewhere(data);return }
        when(kind) {
            "rtc-ice" -> {
                if(ended.ended(peer,callId))return
                val c=call
                if(c!=null && (c.peer!=peer || c.callId!=callId))return
                val path=IcePath(data.opt("sdpMid") as? String,data.optInt("sdpMLineIndex",0),data.optString("candidate"))
                if(ice.push(peer,callId,path) && c?.iceReady==true)drainIce(c)
            }
            "invite" -> invite(peer,callId,data,notice)
            else -> {
                val c=call
                if(c==null || c.peer!=peer || c.callId!=callId) {
                    if(kind=="end" || kind=="reject") { ended.ended(peer,callId,true);ice.drop(peer,callId) }
                    return
                }
                when(kind) {
                    "accept" -> if(c.direction==Direction.OUT && c.status==Status.RINGING && !c.accepting) { main.remove(c.timeout);acceptedByRemote(c,data) }
                    // Once per call: a repeated one never keeps a call ringing for ever.
                    "answering" -> if(c.direction==Direction.OUT && c.status==Status.RINGING && !c.accepting && !c.answering) {
                        c.answering=true;c.ringingSince=null
                        main.remove(c.timeout);main.postDelayed(c.timeout,CallTiming.ANSWERING_MS)
                        host.log("ЗВОНОК","собеседник отвечает (разрешает микрофон)");publish()
                    }
                    "reject" -> { host.toast(host.text(CallHost.Text.REJECTED));teardown("declined") }
                    "busy" -> { host.toast(host.text(CallHost.Text.BUSY));teardown("busy") }
                    // The person called whose own ring time ran out first (it starts at the server, this one at the server's
                    // answer, so it nearly always does): no answer, not a call cancelled (emulators 2026-11-04: half the calls
                    // nobody answered read «Call cancelled», without «X не отвечает»). Older phones send that end too.
                    "end" -> if(c.direction==Direction.OUT && c.status==Status.RINGING && unansweredEnd(c))teardown("timeout")
                        else { host.toast(host.text(CallHost.Text.ENDED));teardown(null) }
                    "restart","restart-answer","restart-request" -> restartSignal(c,data)
                }
            }
        }
    }
    private fun invite(peer:String,callId:String?,data:JSONObject,notice:CallNotice?,attempt:Int=0) {
        val now=clock()
        if(notice!=null && !notice.live(now))return
        val sentAt=(data.opt("sentAt") as? Number)?.toLong()
        if(callId==null || ended.ended(peer,callId) || (data.has("sentAt") && sentAt==null) || !CallTiming.inviteFresh(sentAt,wall())) {
            ended.ended(peer,callId,true);ice.drop(peer,callId)
            notice?.let { acceptGate.finish(it.ref);engine.dismissIncoming(it.ref) }
            return
        }
        host.context(peer) { found ->
            // The page could not answer (a reload, not ready yet): asked again a few times; still no answer, it does not ring -
            // a block is the page's to know (security review 2026-10-21).
            if(found==null) { if(attempt<5)main.postDelayed(Runnable { invite(peer,callId,data,notice,attempt+1) },1_000);return@context }
            val ctx=found
            // Ended while it was asked (the caller hung up, another phone of this account answered).
            if(ended.ended(peer,callId) || (notice!=null && !notice.live(clock())))return@context
            if(ctx.optBoolean("allowed")!=true || ctx.optBoolean("incomingOk",true)!=true) {
                // Refused (a block, «who can write me»): it never rings and is never answered «busy».
                ended.ended(peer,callId,true);ice.drop(peer,callId);notice?.let { engine.dismissIncoming(it.ref) };return@context
            }
            // The same call learned again (its notice after the line, or the other way round): no «busy» to its own caller.
            val same=call?.let { it.peer==peer && it.callId==callId } ?: false
            if(same) {
                val c=call!!
                if(c.noticeRef==null && notice!=null) { c.noticeRef=notice.ref;c.noticeExpiresAt=notice.expiresAt;c.noticeDeadline=notice.deadline(clock())
                    engine.bindIncoming(notice.ref,notice.expiresAt,maxOf(0L,c.noticeDeadline!!-clock())) }
                consumeNoticePress(accept=true,fromInvite=true)
                return@context
            }
            if(call!=null || ctx.optBoolean("voice")) {
                ice.drop(peer,callId)
                signal(peer,JSONObject().put("kind","busy").put("callId",callId))
                if(call==null && notice!=null)engine.dismissIncoming(notice.ref)
                return@context
            }
            val c=Call(peer,callId,Direction.IN).also { it.name=ctx.optString("name");it.relay=ctx.optBoolean("relay");it.offerSdp=data.optString("sdp").takeIf { s -> s.isNotEmpty() };it.offerType=data.optString("sdpType","offer") }
            if(notice!=null) { c.noticeRef=notice.ref;c.noticeExpiresAt=notice.expiresAt;c.noticeDeadline=notice.deadline(clock())
                engine.bindIncoming(notice.ref,notice.expiresAt,maxOf(0L,c.noticeDeadline!!-clock())) }
            call=c;myPaths=ArrayList()
            main.postDelayed(c.timeout,if(notice!=null)maxOf(0L,c.noticeDeadline!!-clock()) else CallTiming.RING_MS)
            host.ring(peer,c.name,true)
            c.lockBypassed=true;host.lockBypass(true)
            host.touch(peer)
            publish()
            // «Принять» / «Отклонить» pressed on the notice before this invite came.
            consumeNoticePress(accept=true,fromInvite=true)
        }
    }
    private fun consumeNoticePress(accept:Boolean,fromInvite:Boolean=false) {
        val take={ pressedAccept:Boolean ->
            val c=call
            val ringing=c!=null && c.direction==Direction.IN && c.status==Status.RINGING && !c.accepting
            val gate=if(pressedAccept)acceptGate else declineGate
            if(ringing && gate.take(true,c!!.noticeRef,c.noticeExpiresAt,c.noticeDeadline)) { if(pressedAccept)accept() else reject();true } else false
        }
        if(fromInvite) {
            // A press saved before this controller heard of the call (a cold start from the notice): pulled now, decline first.
            if(take(false) || take(true))return
            for(pressed in listOf(false,true)) engine.consumeNoticePress(pressed) { ref,expiresAt,remaining -> main.post {
                val c=call ?: return@post
                if(c.noticeRef!=ref)return@post
                if((if(pressed)acceptGate else declineGate).request(ref,expiresAt,remaining))take(pressed)
            } }
            return
        }
        engine.consumeNoticePress(accept) { ref,expiresAt,remaining -> main.post {
            val c=call
            if(c!=null && c.noticeRef!=ref)return@post
            val gate=if(accept)acceptGate else declineGate
            if(gate.request(ref,expiresAt,remaining))take(accept)
        } }
    }
    private fun handledElsewhere(data:JSONObject) {
        if(data.optString("phone")==thisPhone)return
        val caller=data.optString("caller");val callId=data.optString("callId")
        if(caller.isEmpty() || callId.isEmpty() || callId.length>128)return
        ended.ended(caller,callId,true);ice.drop(caller,callId)
        val c=call ?: return
        if(c.direction==Direction.IN && c.status==Status.RINGING && !c.accepting && c.peer==caller && c.callId==callId) {
            host.log("ЗВОНОК",if(data.optString("how")=="accepted")"ответили на другом телефоне" else "отклонили на другом телефоне")
            teardown("elsewhere")
        }
    }
    /** The server's `call_declined` for [ref], the call wake of a call ringing here: another phone of this
     * account declined it with its decline-only key (calls/CallDeclineKey) - it stops ringing here too. */
    fun declinedElsewhere(ref:String) {
        val c=call ?: return
        if(c.direction==Direction.IN && c.status==Status.RINGING && !c.accepting && c.noticeRef==ref) {
            ended.ended(c.peer,c.callId,true);ice.drop(c.peer,c.callId)
            host.log("ЗВОНОК","отклонили на другом телефоне");teardown("elsewhere")
        }
    }
    private fun announceHandled(c:Call,how:String)=signal(host.me,JSONObject().put("kind","handled").put("callId",c.callId).put("caller",c.peer).put("how",how).put("phone",thisPhone))

    // ---------- the person called ----------
    fun accept() {
        val c=call ?: return
        if(c.direction!=Direction.IN || c.status!=Status.RINGING || c.accepting)return
        c.accepting=true;main.remove(c.timeout)
        c.noticeRef?.let { engine.dismissIncoming(it) }
        host.ring(c.peer,c.name,false)
        myPaths=ArrayList();publish()
        // Android asks for the microphone first: the caller is told, so its ring time does not run out under that window.
        if(!engine.micAllowed())signal(c.peer,JSONObject().put("kind","answering").put("callId",c.callId))
        host.iceServers { servers -> if(call!==c)return@iceServers
            withMic(c) { engine.startAsCallee(servers,c.relay) { started -> main.post { if(call!==c)return@post
                if(started.isFailure)return@post acceptFailed(c,started.exceptionOrNull()!!)
                val answer={ engine.createAnswer { r -> main.post { if(call!==c)return@post
                    r.onFailure { acceptFailed(c,it) }.onSuccess { a ->
                        signal(c.peer,JSONObject().put("kind","accept").put("callId",c.callId).put("sdp",a.sdp).put("sdpType",a.type)) { sent ->
                            if(call!==c)return@signal
                            if(sent.isFailure)return@signal acceptFailed(c,sent.exceptionOrNull()!!)
                            announceHandled(c,"accepted")
                            c.status=Status.ACTIVE;c.startedAt=wall()
                            engine.foreground(true,c.name);publish();host.log("ЗВОНОК","разговор начался")
                        }
                    } } } }
                val sdp=c.offerSdp
                if(sdp==null)answer() else engine.setRemote(sdp,c.offerType ?: "offer") { set -> main.post { if(call!==c)return@post
                    if(set.isFailure)return@post acceptFailed(c,set.exceptionOrNull()!!)
                    c.iceReady=true;drainIce(c);answer() } }
            } } }
        }
    }
    private fun acceptFailed(c:Call,e:Throwable) {
        if(call!==c)return
        host.log("ОШИБКА","не удалось принять звонок: ${e.message}")
        host.toast(if((e.message ?: "").contains("mic"))host.text(CallHost.Text.NO_MIC) else host.text(CallHost.Text.FAILED),true)
        reject()
    }
    private fun acceptedByRemote(c:Call,data:JSONObject) {
        c.accepting=true
        val go={
            c.status=Status.ACTIVE;c.startedAt=wall()
            if(c.muted)engine.setMuted(true)
            if(c.speakerOn)engine.setSpeaker(true)
            engine.foreground(true,c.name);publish()
            host.log("ЗВОНОК","разговор начался (собеседник ответил)")
            resendPaths()
        }
        val sdp=data.optString("sdp")
        if(sdp.isEmpty())go() else engine.setRemote(sdp,data.optString("sdpType","answer")) { r -> main.post { if(call!==c)return@post
            if(r.isFailure) { host.toast(host.text(CallHost.Text.NO_MIC),true);end(true,null);return@post }
            c.iceReady=true;drainIce(c);go() } }
    }
    fun reject() {
        val c=call ?: return
        signal(c.peer,JSONObject().put("kind","reject").put("callId",c.callId))
        // The server is told too, by this phone's decline-only key (CallDeclineKey) - the caller hears «отклонено»
        // even if the sealed reject is lost; a second one changes nothing there.
        if(c.direction==Direction.IN)c.noticeRef?.let { CallDeclineKey.declineInBackground(it,null) }
        if(c.direction==Direction.IN)announceHandled(c,"declined")
        teardown("declined")
    }
    fun end(notifyPeer:Boolean,reason:String?) {
        val c=call ?: return
        if(notifyPeer)signal(c.peer,JSONObject().put("kind","end").put("callId",c.callId))
        teardown(reason)
    }
    fun setMuted(muted:Boolean) { val c=call ?: return;c.muted=muted;engine.setMuted(muted);publish() }
    fun setSpeaker(on:Boolean) { val c=call ?: return;c.speakerOn=on;engine.setSpeaker(on) { ok -> if(!ok)main.post { host.log("ОШИБКА","звук не переключён") } };publish() }
    fun setMinimized(on:Boolean) {
        val c=call ?: return;c.minimized=on
        // The lock stepped aside for the call card only: the rest of the app is not opened by a minimised call.
        if(on && c.lockBypassed) { c.lockBypassed=false;host.lockBypass(false) }
        publish()
    }
    /** A new page of the same account (a reload): it learns this call again. */
    fun republish()=publish()
    /** The name of [peer] learned after the call came - the
     * screen, the waiting notice and its ring screen say it now. Only while the call has no name of its own. */
    fun named(peer:String,name:String) {
        val c=call ?: return
        if(c.peer!=peer || c.name.isNotEmpty() || name.isBlank())return
        c.name=name
        if(c.direction==Direction.IN && c.status==Status.RINGING)host.callerNamed(c.noticeRef,name)
        publish()
    }

    private fun teardown(reason:String?) {
        val c=call ?: return
        ended.ended(c.peer,c.callId,true);ice.drop(c.peer,c.callId)
        acceptGate.finish(c.noticeRef);declineGate.finish(c.noticeRef)
        c.noticeRef?.let { engine.dismissIncoming(it) }
        main.remove(c.timeout)
        host.ring(c.peer,c.name,false)
        clearReconnect()
        engine.hangup();engine.foreground(false)
        call=null
        val outcome=when {
            c.status==Status.ACTIVE -> "answered"
            reason=="declined" || reason=="busy" -> "declined"
            c.direction==Direction.OUT && reason!="timeout" -> "cancelled"
            else -> "missed"
        }
        // The caller's record of the call is the chat entry on every phone of both sides.
        if(c.direction==Direction.OUT && reason !in setOf("elsewhere","blocked","account-boundary"))
            host.record(c.peer,c.callId,if(reason=="busy")"missed" else outcome,
                if(outcome=="answered")(wall()-c.startedAt).coerceIn(0L,86_400_000L) else null)
        // This phone's own line of a call it was called on: not when another phone of this account took it,
        // a block ended it or the account closed under it.
        if(c.direction==Direction.IN && reason !in setOf("elsewhere","blocked","account-boundary"))
            host.trace(c.peer,c.callId,when { c.status==Status.ACTIVE -> "answered";reason=="declined" -> "declined";else -> "missed" },
                if(c.status==Status.ACTIVE)(wall()-c.startedAt).coerceIn(0L,86_400_000L) else null)
        if(c.direction==Direction.OUT && c.status!=Status.ACTIVE && reason=="timeout")host.noAnswer(c.peer,c.name.ifEmpty { host.text(CallHost.Text.UNKNOWN) })
        if(c.lockBypassed && reason!="account-boundary")host.lockBypass(false)
        publish()
    }

    // ---------- paths ----------
    private fun onOwnPath(sdpMid:String?,index:Int,candidate:String) {
        val c=call ?: return
        val body=JSONObject().put("kind","rtc-ice").put("callId",c.callId).put("sdpMid",sdpMid ?: JSONObject.NULL).put("sdpMLineIndex",index).put("candidate",candidate)
        myPaths.add(body)
        if(c.holdIce)return
        signal(c.peer,JSONObject(body.toString()))
    }
    private fun resendPaths() { val c=call ?: return;for(p in myPaths)signal(c.peer,JSONObject(p.toString())) }
    private fun drainIce(c:Call) {
        if(call!==c || !c.iceReady)return
        for(p in ice.take(c.peer,c.callId))engine.addIce(p)
    }
    /** The server connection came back (no lock in v2): an active call sends its paths again or asks for fresh ones. */
    fun onSignalingBack() {
        val c=call ?: return
        if(c.status!=Status.ACTIVE)return
        if(c.reconnecting)scheduleRestart(0) else if(c.direction==Direction.OUT && c.restartId!=null)scheduleRestart(0,requested=true) else resendPaths()
    }

    // ---------- the ICE restart after a network change (point 60) ----------
    private fun scheduleRestart(delay:Long,requested:Boolean=false) {
        restartTimer?.let { main.remove(it) };restartTimer=null
        val c=call ?: return
        if(c.status!=Status.ACTIVE || !(c.reconnecting || (requested && c.direction==Direction.OUT)))return
        restartTimer=Runnable { if(c.direction==Direction.OUT)restartIce(c,requested) else askRestart(c) }.also { main.postDelayed(it,delay) }
    }
    private fun askRestart(c:Call) {
        if(call!==c || !c.reconnecting)return
        scheduleRestart(CallTiming.RESTART_EVERY_MS)
        signal(c.peer,JSONObject().put("kind","restart-request").put("callId",c.callId))
    }
    private fun restartIce(c:Call,requested:Boolean) {
        if(call!==c || c.status!=Status.ACTIVE || !(c.reconnecting || requested))return
        if(c.reconnecting)scheduleRestart(CallTiming.RESTART_EVERY_MS)
        if(!host.online())return // Made and never delivered it would leave the connection half restarted; the next try or the server's return makes it.
        val id=hex8()
        c.restartId=id;c.restartBusy=id;c.iceReady=false;c.holdIce=true;myPaths=ArrayList()
        freshPass(c) { if(call!==c || c.restartId!=id) { if(c.restartBusy==id)c.restartBusy=null;return@freshPass }
        engine.restartOffer { r -> main.post {
            if(call!==c || c.restartId!=id) { if(c.restartBusy==id)c.restartBusy=null;return@post }
            r.onFailure {
                if(c.restartBusy==id)c.restartBusy=null
                c.restartId=null
                if(!c.reconnecting) { c.holdIce=false;c.iceReady=true;drainIce(c) }
            }.onSuccess { offer ->
                signal(c.peer,JSONObject().put("kind","restart").put("callId",c.callId).put("restartId",id).put("sdp",offer.sdp).put("sdpType",offer.type)) { sent ->
                    if(c.restartBusy==id)c.restartBusy=null
                    if(call!==c)return@signal
                    if(sent.isFailure) { if(c.restartId==id) { c.restartId=null;if(!c.reconnecting) { c.holdIce=false;c.iceReady=true;drainIce(c) } };return@signal }
                    c.lastRestartAt=clock()
                    if(c.restartId!=id && c.answeredRestartId!=id)return@signal
                    c.holdIce=false;resendPaths()
                }
            }
        } } }
    }
    /** Review 2026-11-24: a relay-only call's restart gathers new TURN allocations - with a fresh pass, not the one the call
     * started with (it may have run out). Others go on at once. Main. */
    private fun freshPass(c:Call,then:()->Unit) {
        if(!c.relay) { then();return }
        host.iceServers { servers -> if(call!==c)return@iceServers;engine.refreshIce(servers,true) { main.post { if(call===c)then() } } }
    }
    private fun restartSignal(c:Call,data:JSONObject) {
        if(c.status!=Status.ACTIVE)return
        val kind=data.optString("kind")
        if(kind=="restart-request") {
            if(c.direction!=Direction.OUT)return
            if(c.restartBusy!=null || (c.lastRestartAt!=null && clock()-c.lastRestartAt!!<CallTiming.RESTART_EVERY_MS-1000))return
            scheduleRestart(0,requested=true);return
        }
        val rid=data.optString("restartId");val sdp=data.optString("sdp")
        if(rid.isEmpty() || rid.length>64 || sdp.isEmpty())return
        if(kind=="restart" && c.direction==Direction.IN) {
            if(!c.restartIdsSeen.add(rid))return
            if(c.restartIdsSeen.size>64)c.restartIdsSeen.remove(c.restartIdsSeen.first())
            c.iceReady=false;c.restartSeen=rid
            val wait=c.restartAnsweredAt?.let { it+CallTiming.RESTART_ANSWER_GAP_MS-clock() } ?: 0L
            main.postDelayed(Runnable { answerRestart(c,rid,sdp) },maxOf(0L,wait))
        } else if(kind=="restart-answer" && c.direction==Direction.OUT && rid==c.restartId) {
            engine.setRemote(sdp,"answer") { r -> main.post {
                if(call!==c || c.restartId!=rid)return@post
                if(r.isFailure)return@post
                c.restartId=null;c.answeredRestartId=rid;c.iceReady=true;drainIce(c)
                if(c.reconnecting)scheduleRestart(CallTiming.RESTART_EVERY_MS)
            } }
        }
    }
    private fun answerRestart(c:Call,rid:String,sdp:String) {
        if(call!==c || c.restartSeen!=rid)return
        c.restartAnsweredAt=clock()
        freshPass(c) { if(call!==c || c.restartSeen!=rid)return@freshPass
        engine.setRemote(sdp,"offer") { set -> main.post {
            if(call!==c || c.restartSeen!=rid)return@post
            c.iceReady=true;drainIce(c)
            if(set.isFailure)return@post
            myPaths=ArrayList()
            engine.createAnswer { r -> main.post {
                if(call!==c || c.restartSeen!=rid)return@post
                r.onSuccess { a ->
                    signal(c.peer,JSONObject().put("kind","restart-answer").put("callId",c.callId).put("restartId",rid).put("sdp",a.sdp).put("sdpType",a.type))
                    if(c.reconnecting)scheduleRestart(CallTiming.RESTART_EVERY_MS)
                }
            } }
        } } }
    }

    // ---------- the connection's life ----------
    private fun onConnection(state:String) {
        host.log("ЗВОНОК","состояние: $state")
        val c=call ?: return
        when(state) {
            "CONNECTED","COMPLETED" -> if(c.reconnecting) { c.reconnecting=false;c.holdIce=false;clearReconnect();host.tone("reconnected");publish() }
            "DISCONNECTED","FAILED" -> if(c.status==Status.ACTIVE && !c.reconnecting) {
                c.reconnecting=true;publish();host.tone("reconnect")
                scheduleRestart(CallTiming.RESTART_FIRST_MS)
                reconnectTimer=Runnable { if(call===c && c.reconnecting) { host.tone("dropped");host.toast(host.text(CallHost.Text.ENDED));end(true,null) } }
                    .also { main.postDelayed(it,CallTiming.RECONNECT_GRACE_MS) }
            }
            "CLOSED" -> if(c.status==Status.ACTIVE) { host.tone("dropped");host.toast(host.text(CallHost.Text.ENDED));end(true,null) }
        }
    }
    private fun clearReconnect() {
        reconnectTimer?.let { main.remove(it) };reconnectTimer=null
        restartTimer?.let { main.remove(it) };restartTimer=null
        host.tone("reconnect-stop")
    }

    // ---------- what the screen and the page see ----------
    /** The call screen's model (NativeCallScreen): {mini, name, status, peer, buttons:[{kind,label,pressed}], phase, muted}, or null. */
    fun screen():JSONObject? {
        val c=call ?: return null
        val name=c.name.ifEmpty { host.text(CallHost.Text.UNKNOWN) }
        val status=when {
            c.status==Status.ACTIVE && c.reconnecting -> host.text(CallHost.Text.LOST)
            c.status==Status.ACTIVE -> { val s=maxOf(0L,(wall()-c.startedAt)/1000);"%02d:%02d".format(s/60,s%60) }
            c.direction==Direction.IN -> host.text(CallHost.Text.INCOMING)
            c.answering -> host.text(CallHost.Text.ANSWERING)
            else -> host.text(CallHost.Text.CALLING)
        }
        fun b(kind:String,t:CallHost.Text,pressed:Boolean?=null)=JSONObject().put("kind",kind).put("label",host.text(t)).apply { if(pressed!=null)put("pressed",pressed) }
        val buttons=JSONArray()
        if(c.direction==Direction.IN && c.status==Status.RINGING) { buttons.put(b("reject",CallHost.Text.REJECT));buttons.put(b("accept",CallHost.Text.ACCEPT)) }
        else { buttons.put(b("speaker",CallHost.Text.SPEAKER,c.speakerOn));buttons.put(b("mute",CallHost.Text.MIC,c.muted))
            buttons.put(b("hangup",if(c.status==Status.ACTIVE)CallHost.Text.HANGUP else CallHost.Text.CANCEL)) }
        // The screen's motion: whether it rings in, rings out or talks, and the microphone.
        val phase=when { c.status==Status.ACTIVE -> "active";c.direction==Direction.IN -> "incoming";else -> "calling" }
        return JSONObject().put("mini",c.minimized).put("name",name).put("status",status).put("peer",c.peer).put("buttons",buttons)
            .put("phase",phase).put("muted",c.muted)
    }
    /** A button of the screen: accept, reject, hangup, mute, speaker, mini-hangup. */
    fun tap(kind:String) {
        val c=call ?: return
        when(kind) {
            "accept" -> accept()
            "reject" -> reject()
            "hangup","mini-hangup" -> if(c.direction==Direction.IN && c.status==Status.RINGING)reject() else end(true,null)
            "mute" -> setMuted(!c.muted)
            "speaker" -> setSpeaker(!c.speakerOn)
            // The screen's sound chooser: it routed the sound itself; the call keeps whether the speaker is on.
            "speaker-on" -> setSpeaker(true)
            "speaker-off" -> setSpeaker(false)
        }
    }
    private fun publish() {
        val c=call
        host.state(c?.let { JSONObject().put("native",true).put("peer",it.peer).put("callId",it.callId)
            .put("direction",if(it.direction==Direction.OUT)"out" else "in").put("status",if(it.status==Status.ACTIVE)"active" else "ringing") })
        changed()
    }
}

/** Where the call logic runs its steps (Main on the phone; a test runs them by hand). */
internal interface CallScheduler {
    fun post(r:Runnable)
    fun postDelayed(r:Runnable,ms:Long)
    fun remove(r:Runnable)
}
internal class MainScheduler:CallScheduler {
    private val h=android.os.Handler(android.os.Looper.getMainLooper())
    override fun post(r:Runnable) { h.post(r) }
    override fun postDelayed(r:Runnable,ms:Long) { h.postDelayed(r,ms) }
    override fun remove(r:Runnable) { h.removeCallbacks(r) }
}
/** What the media engine tells the call logic (CallRtcPlugin.NativeEvents through NativeCallEngine). */
internal interface CallMediaEvents {
    fun iceCandidate(sdpMid:String?,sdpMLineIndex:Int,candidate:String?)
    fun connectionState(state:String?)
    fun acceptRequested()
    fun declineRequested()
}
/** The media engine as the call logic uses it (NativeCallEngine on the phone, a fake in CallControllerTest). */
internal interface CallMedia {
    fun micAllowed():Boolean
    fun listen(events:CallMediaEvents?)
    fun startAsCaller(ice:JSONArray,relay:Boolean,done:(Result<NativeCallEngine.Sdp>)->Unit)
    fun startAsCallee(ice:JSONArray,relay:Boolean,done:(Result<JSONObject>)->Unit)
    fun setRemote(sdp:String,type:String,done:(Result<JSONObject>)->Unit)
    fun createAnswer(done:(Result<NativeCallEngine.Sdp>)->Unit)
    fun restartOffer(done:(Result<NativeCallEngine.Sdp>)->Unit)
    /** New ICE servers (a fresh TURN pass) for the connection's next gathering; [done] once applied. */
    fun refreshIce(ice:JSONArray,relay:Boolean,done:()->Unit) { done() }
    fun addIce(path:IcePath,done:(Result<JSONObject>)->Unit={})
    fun setMuted(muted:Boolean)
    fun setSpeaker(on:Boolean,done:(Boolean)->Unit={})
    fun hangup()
    fun foreground(on:Boolean,peerName:String="")
    fun bindIncoming(ref:String,expiresAt:Long,remainingMs:Long)
    fun dismissIncoming(ref:String)
    fun consumeNoticePress(accept:Boolean,done:(String,Long,Long?)->Unit)
}
