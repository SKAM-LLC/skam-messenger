package com.skammessenger.calls

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The native call logic (NativeCallController) against calls.js's protocol, with a fake page, engine and clock.
 * Needs org.json on the JVM (the QA project's test run adds it; android.jar's is a stub). */
class CallControllerTest {
    private val peer="P".repeat(43);private val other="Q".repeat(43);private val me="M".repeat(43)
    private var now=1_000_000L

    private inner class Sched:CallScheduler {
        val later=ArrayList<Pair<Long,Runnable>>()
        override fun post(r:Runnable) { r.run() }
        override fun postDelayed(r:Runnable,ms:Long) { later.add(now+ms to r) }
        override fun remove(r:Runnable) { later.removeAll { it.second===r } }
        fun advance(ms:Long) { now+=ms;while(true) { val due=later.filter { it.first<=now }.minByOrNull { it.first } ?: break;later.remove(due);due.second.run() } }
    }
    private class Media:CallMedia {
        val calls=ArrayList<String>();var events:CallMediaEvents?=null
        var mic=true
        override fun micAllowed()=mic
        override fun listen(events:CallMediaEvents?) { this.events=events }
        val relays=ArrayList<Boolean>()
        override fun startAsCaller(ice:JSONArray,relay:Boolean,done:(Result<NativeCallEngine.Sdp>)->Unit) { calls.add("caller");relays.add(relay);done(Result.success(NativeCallEngine.Sdp("offer-sdp","offer"))) }
        override fun startAsCallee(ice:JSONArray,relay:Boolean,done:(Result<JSONObject>)->Unit) { calls.add("callee");relays.add(relay);done(Result.success(JSONObject())) }
        override fun setRemote(sdp:String,type:String,done:(Result<JSONObject>)->Unit) { calls.add("remote:$type");done(Result.success(JSONObject())) }
        override fun createAnswer(done:(Result<NativeCallEngine.Sdp>)->Unit) { calls.add("answer");done(Result.success(NativeCallEngine.Sdp("answer-sdp","answer"))) }
        override fun restartOffer(done:(Result<NativeCallEngine.Sdp>)->Unit) { calls.add("restart");done(Result.success(NativeCallEngine.Sdp("r-sdp","offer"))) }
        override fun refreshIce(ice:JSONArray,relay:Boolean,done:()->Unit) { calls.add("refresh:$relay");done() }
        override fun addIce(path:IcePath,done:(Result<JSONObject>)->Unit) { calls.add("ice:"+path.candidate) }
        override fun setMuted(muted:Boolean) { calls.add("muted:$muted") }
        override fun setSpeaker(on:Boolean,done:(Boolean)->Unit) { calls.add("speaker:$on");done(true) }
        override fun hangup() { calls.add("hangup") }
        override fun foreground(on:Boolean,peerName:String) { calls.add("fg:$on") }
        override fun bindIncoming(ref:String,expiresAt:Long,remainingMs:Long) { calls.add("bind") }
        override fun dismissIncoming(ref:String) { calls.add("dismiss") }
        var savedAccept:Triple<String,Long,Long?>?=null
        override fun consumeNoticePress(accept:Boolean,done:(String,Long,Long?)->Unit) {
            if(accept)savedAccept?.let { (r,e,m) -> savedAccept=null;done(r,e,m) } }
    }
    private inner class Host:CallHost {
        override val me=this@CallControllerTest.me
        val sent=ArrayList<Pair<String,JSONObject>>();val log=ArrayList<String>()
        var sendFails:(JSONObject)->Boolean={ false }
        var contextAnswer:JSONObject?=JSONObject().put("allowed",true).put("incomingOk",true).put("name","QA")
        var heldContext:((JSONObject?)->Unit)?=null;var holdContext=false
        override fun current()=true
        override fun send(peer:String,signal:JSONObject,wake:Boolean,done:(Result<Boolean>)->Unit) {
            sent.add(peer to signal);done(if(sendFails(signal))Result.failure(Exception("down")) else Result.success(false)) }
        override fun context(peer:String,done:(JSONObject?)->Unit) { if(holdContext)heldContext=done else done(contextAnswer) }
        override fun iceServers(done:(JSONArray)->Unit)=done(JSONArray())
        override fun requestMic(done:(Boolean)->Unit)=done(true)
        override fun ring(peer:String,name:String,on:Boolean) { log.add("ring:$on") }
        override fun tone(kind:String) { log.add("tone:$kind") }
        override fun lockBypass(on:Boolean) { log.add("lock:$on") }
        override fun record(peer:String,callId:String,outcome:String,durationMs:Long?) { log.add("record:$outcome") }
        override fun trace(peer:String,callId:String,outcome:String,durationMs:Long?) { log.add("trace:$outcome:${durationMs ?: "-"}") }
        override fun callerNamed(ref:String?,name:String) { log.add("named:$name") }
        override fun noAnswer(peer:String,name:String) { log.add("noAnswer") }
        override fun touch(peer:String) {}
        override fun state(call:JSONObject?) {}
        override fun toast(text:String,error:Boolean) { log.add("toast:$text") }
        var up=true
        override fun online()=up
        override fun text(key:CallHost.Text)=key.name
        fun kinds()=sent.map { it.second.optString("kind") }
    }
    private fun setup():Triple<NativeCallController,Host,Pair<Media,Sched>> {
        val host=Host();val media=Media();val sched=Sched()
        return Triple(NativeCallController(host,media,sched,{ now },{ now }),host,media to sched)
    }
    private fun invite(id:String,from:String=peer)=JSONObject().put("call",true).put("kind","invite").put("callId",id).put("sdp","offer-sdp").put("sdpType","offer").put("sentAt",now)

    @Test fun anOutgoingCallBecomesATalk() {
        val (c,host,ms)=setup();val (media,_)=ms
        c.start(peer)
        assertEquals(listOf("invite"),host.kinds())
        assertTrue(host.sent[0].second.optBoolean("call"))
        val id=host.sent[0].second.optString("callId")
        c.onSignal(peer,JSONObject().put("kind","accept").put("callId",id).put("sdp","answer-sdp").put("sdpType","answer"),null)
        assertEquals(NativeCallController.Status.ACTIVE,c.call?.status)
        assertTrue("remote:answer" in media.calls && "fg:true" in media.calls)
        c.tap("hangup")
        assertNull(c.call)
        assertEquals("end",host.kinds().last())
        assertTrue("record:answered" in host.log)
    }
    @Test fun anIncomingCallIsAnsweredAndOtherPhonesTold() {
        val (c,host,ms)=setup();val (media,_)=ms
        c.onSignal(peer,invite("in1"),null)
        assertEquals(NativeCallController.Status.RINGING,c.call?.status)
        assertTrue("ring:true" in host.log && "lock:true" in host.log)
        assertEquals(listOf("reject","accept"),(0 until 2).map { c.screen()!!.getJSONArray("buttons").getJSONObject(it).getString("kind") })
        c.tap("accept")
        assertEquals(listOf("callee","remote:offer","answer"),media.calls.filter { it=="callee" || it.startsWith("remote") || it=="answer" })
        assertEquals(listOf("accept","handled"),host.kinds())
        assertEquals(me,host.sent[1].first)
        assertEquals(NativeCallController.Status.ACTIVE,c.call?.status)
    }
    /** A call with a person who is not an added contact goes through the relay only, on
     * either side; a contact's call as before. */
    @Test fun aStrangersCallGoesThroughTheRelayOnly() {
        val (out,outHost,outMs)=setup()
        outHost.contextAnswer=JSONObject().put("allowed",true).put("incomingOk",true).put("name","QA").put("relay",true)
        out.start(peer)
        assertEquals(listOf(true),outMs.first.relays)
        val (inc,incHost,incMs)=setup()
        incHost.contextAnswer=JSONObject().put("allowed",true).put("incomingOk",true).put("name","QA").put("relay",true)
        inc.onSignal(peer,invite("in-relay"),null);inc.tap("accept")
        assertEquals(listOf(true),incMs.first.relays)
        val (friend,_,friendMs)=setup()
        friend.onSignal(peer,invite("in-friend"),null);friend.tap("accept")
        assertEquals(listOf(false),friendMs.first.relays)
    }
    /** The phone called keeps its own line of each call (the caller's record may never come). */
    @Test fun aCallThisPhoneWasCalledOnLeavesItsOwnTrace() {
        val (c,host,ms)=setup();val (_,sched)=ms
        fun lines()=host.log.filter { it.startsWith("trace") || it.startsWith("record") }
        c.onSignal(peer,invite("t1"),null);c.tap("accept");sched.advance(65_000)
        c.onSignal(peer,JSONObject().put("kind","end").put("callId","t1"),null)
        assertEquals(listOf("trace:answered:65000"),lines())
        c.onSignal(peer,invite("t2"),null);c.tap("reject")
        c.onSignal(peer,invite("t3"),null);c.onSignal(peer,JSONObject().put("kind","end").put("callId","t3"),null)
        assertEquals(listOf("trace:answered:65000","trace:declined:-","trace:missed:-"),lines())
        // Taken on another phone of this account: that phone keeps it.
        c.onSignal(peer,invite("t4"),null)
        c.onSignal(me,JSONObject().put("kind","handled").put("callId","t4").put("caller",peer).put("how","accepted").put("phone","other-phone"),null)
        assertEquals(3,lines().size)
        // An outgoing call is the caller's record, never a trace.
        c.start(peer);c.tap("hangup")
        assertEquals("record:cancelled",lines().last());assertEquals(3,lines().count { it.startsWith("trace") })
    }
    /** A caller who is not a contact gets the server's name while the call rings - once, for that caller. */
    @Test fun aStrangersNameComesLate() {
        val (c,host,_)=setup()
        host.contextAnswer=JSONObject().put("allowed",true).put("incomingOk",true).put("name","")
        c.onSignal(peer,invite("n1"),null)
        assertEquals("UNKNOWN",c.screen()!!.getString("name"))
        c.named(other,"Other");c.named(peer," ")
        assertEquals("UNKNOWN",c.screen()!!.getString("name"))
        c.named(peer,"Шухрат")
        assertEquals("Шухрат",c.screen()!!.getString("name"))
        assertEquals(listOf("named:Шухрат"),host.log.filter { it.startsWith("named") })
        c.named(peer,"Later")
        assertEquals("Шухрат",c.screen()!!.getString("name"))
    }
    @Test fun aSecondCallerHearsBusy() {
        val (c,host,_)=setup()
        c.onSignal(peer,invite("a"),null)
        c.onSignal(other,invite("b"),null)
        assertEquals(other,host.sent.last().first);assertEquals("busy",host.kinds().last())
        assertEquals(peer,c.call?.peer)
    }
    @Test fun answeredOnAnotherPhoneStopsRingingWithoutARecord() {
        val (c,host,_)=setup()
        c.onSignal(peer,invite("h1"),null)
        c.onSignal(me,JSONObject().put("kind","handled").put("callId","h1").put("caller",peer).put("how","accepted").put("phone","other-phone"),null)
        assertNull(c.call)
        assertFalse(host.log.any { it.startsWith("record") })
        c.onSignal(peer,invite("h1"),null) // a late copy of the same invite
        assertNull(c.call)
    }
    @Test fun nobodyAnswersIn45s() {
        val (c,host,ms)=setup();val (_,sched)=ms
        c.start(peer)
        sched.advance(CallTiming.RING_MS)
        assertNull(c.call)
        assertEquals("end",host.kinds().last())
        assertTrue("record:missed" in host.log && "noAnswer" in host.log)
    }
    /** Emulators 2026-11-19: «Принять» while Android still asks for the microphone - the caller waits, once, for 60 s more. */
    @Test fun anAnswerWaitingForTheMicrophoneStretchesTheRingOnce() {
        val (callee,calleeHost,cms)=setup();val (calleeMedia,_)=cms
        calleeMedia.mic=false
        callee.onSignal(peer,invite("m1"),null);callee.tap("accept")
        assertEquals(listOf("answering","accept","handled"),calleeHost.kinds())
        val (c,host,ms)=setup();val (_,sched)=ms
        c.start(peer);val id=host.sent[0].second.optString("callId")
        sched.advance(30_000)
        c.onSignal(peer,JSONObject().put("kind","answering").put("callId",id),null)
        sched.advance(CallTiming.RING_MS)
        assertEquals(NativeCallController.Status.RINGING,c.call?.status)
        assertEquals("ANSWERING",c.screen()!!.getString("status"))
        c.onSignal(peer,JSONObject().put("kind","answering").put("callId",id),null)
        sched.advance(CallTiming.ANSWERING_MS-CallTiming.RING_MS)
        assertNull(c.call)
        assertTrue("record:missed" in host.log)
    }
    @Test fun theOtherSidesRingRunningOutFirstIsNoAnswer() {
        // Emulators 2026-11-04: its ring time starts at the server, so its end comes just before this side's own timeout.
        val (c,host,ms)=setup();val (_,sched)=ms
        c.start(peer);val id=host.sent[0].second.optString("callId")
        sched.advance(CallTiming.RING_MS-300)
        c.onSignal(peer,JSONObject().put("kind","end").put("callId",id),null)
        assertNull(c.call)
        assertTrue("record:missed" in host.log && "noAnswer" in host.log)
        assertFalse("record:cancelled" in host.log)
    }
    @Test fun anEndEarlyInTheRingIsStillTheOtherSideEnding() {
        val (c,host,ms)=setup();val (_,sched)=ms
        c.start(peer);val id=host.sent[0].second.optString("callId")
        sched.advance(10_000)
        c.onSignal(peer,JSONObject().put("kind","end").put("callId",id),null)
        assertNull(c.call)
        assertTrue("record:cancelled" in host.log);assertFalse("noAnswer" in host.log)
    }
    @Test fun aLostConnectionHas30sToComeBack() {
        val (c,host,ms)=setup();val (media,sched)=ms
        c.start(peer);val id=host.sent[0].second.optString("callId")
        c.onSignal(peer,JSONObject().put("kind","accept").put("callId",id).put("sdp","a").put("sdpType","answer"),null)
        media.events!!.connectionState("DISCONNECTED")
        assertTrue(c.call!!.reconnecting);assertTrue("tone:reconnect" in host.log)
        sched.advance(CallTiming.RESTART_FIRST_MS)
        assertTrue("restart" in media.calls);assertEquals("restart",host.kinds().last())
        media.events!!.connectionState("CONNECTED")
        assertFalse(c.call!!.reconnecting);assertTrue("tone:reconnected" in host.log)
        media.events!!.connectionState("FAILED")
        sched.advance(CallTiming.RECONNECT_GRACE_MS)
        assertNull(c.call);assertTrue("tone:dropped" in host.log)
    }
    @Test fun anAnswerThatDidNotGoOutIsAReject() {
        val (c,host,_)=setup()
        host.sendFails={ it.optString("kind")=="accept" }
        c.onSignal(peer,invite("f1"),null)
        c.accept()
        assertNull(c.call)
        // The other phones hear «declined», never «accepted».
        assertFalse(host.sent.any { it.second.optString("kind")=="handled" && it.second.optString("how")=="accepted" })
        assertTrue(host.sent.any { it.second.optString("kind")=="reject" })
    }
    @Test fun anEndDuringThePrivacyCheckNeverRings() {
        val (c,host,_)=setup()
        host.holdContext=true
        c.onSignal(peer,invite("e1"),null)
        c.onSignal(peer,JSONObject().put("kind","end").put("callId","e1"),null)
        host.heldContext!!(host.contextAnswer)
        assertNull(c.call);assertFalse("ring:true" in host.log)
    }
    @Test fun aRefusedSenderNeverRingsOrHearsBusy() {
        val (c,host,_)=setup()
        host.contextAnswer=JSONObject().put("allowed",true).put("incomingOk",false)
        c.onSignal(peer,invite("r1"),null)
        assertNull(c.call);assertTrue(host.sent.isEmpty())
    }
    @Test fun earlyPathsWaitForTheRemoteDescription() {
        val (c,_,ms)=setup();val (media,_)=ms
        c.onSignal(peer,JSONObject().put("kind","rtc-ice").put("callId","i1").put("sdpMid","0").put("sdpMLineIndex",0).put("candidate","cand-1"),null)
        c.onSignal(peer,invite("i1"),null)
        assertFalse(media.calls.any { it.startsWith("ice:") })
        c.accept()
        assertTrue("ice:cand-1" in media.calls)
    }

    /** Review 2026-11-24: a relay-only call restarts its ICE on a fresh TURN pass, on either side; a contact's call does not. */
    @Test fun aRelayOnlyRestartTakesAFreshPassFirst() {
        val relay=JSONObject().put("allowed",true).put("incomingOk",true).put("name","QA").put("relay",true)
        val (out,outHost,outMs)=setup();outHost.contextAnswer=relay
        val id=talking(out,outHost,incoming=false)
        out.onSignal(peer,JSONObject().put("kind","restart-request").put("callId",id),null);outMs.second.advance(0)
        val calls=outMs.first.calls
        assertEquals("restart",outHost.sent.last().second.optString("kind"))
        assertTrue(calls.indexOf("refresh:true") in 0 until calls.indexOf("restart"))
        val (inc,incHost,incMs)=setup();incHost.contextAnswer=relay
        val inId=talking(inc,incHost,incoming=true)
        incMs.first.events!!.connectionState("DISCONNECTED");incMs.second.advance(CallTiming.RESTART_FIRST_MS)
        inc.onSignal(peer,JSONObject().put("kind","restart").put("callId",inId).put("restartId","r1").put("sdp","r-offer").put("sdpType","offer"),null)
        incMs.second.advance(0)
        assertEquals("restart-answer",incHost.kinds().last())
        val got=incMs.first.calls
        assertTrue(got.lastIndexOf("refresh:true") in 0 until got.lastIndexOf("remote:offer"))
        val (plain,plainHost,plainMs)=setup()
        val plainId=talking(plain,plainHost,incoming=false)
        plain.onSignal(peer,JSONObject().put("kind","restart-request").put("callId",plainId),null);plainMs.second.advance(0)
        assertTrue(plainMs.first.calls.none { it.startsWith("refresh") })
    }
    private fun talking(c:NativeCallController,host:Host,incoming:Boolean):String {
        if(incoming) { c.onSignal(peer,invite("t1"),null);c.accept();return "t1" }
        c.start(peer);val id=host.sent[0].second.optString("callId")
        c.onSignal(peer,JSONObject().put("kind","accept").put("callId",id).put("sdp","a").put("sdpType","answer"),null)
        return id
    }
    @Test fun theCalleeCutOffAsksForFreshPaths() {
        val (c,host,ms)=setup();val (media,sched)=ms
        val id=talking(c,host,incoming=true)
        media.events!!.connectionState("DISCONNECTED")
        sched.advance(CallTiming.RESTART_FIRST_MS)
        assertEquals("restart-request",host.kinds().last())
        // The caller's offer comes: answered once, a replay changes nothing.
        val offer=JSONObject().put("kind","restart").put("callId",id).put("restartId","r1").put("sdp","r-offer").put("sdpType","offer")
        c.onSignal(peer,offer,null);sched.advance(0)
        assertEquals("restart-answer",host.kinds().last())
        val answers=host.kinds().count { it=="restart-answer" }
        c.onSignal(peer,JSONObject(offer.toString()),null);sched.advance(CallTiming.RESTART_ANSWER_GAP_MS)
        assertEquals(answers,host.kinds().count { it=="restart-answer" })
    }
    @Test fun theCallerRestartsWhenAskedAndAppliesTheAnswer() {
        val (c,host,ms)=setup();val (media,sched)=ms
        val id=talking(c,host,incoming=false)
        c.onSignal(peer,JSONObject().put("kind","restart-request").put("callId",id),null);sched.advance(0)
        val restart=host.sent.last().second
        assertEquals("restart",restart.optString("kind"))
        c.onSignal(peer,JSONObject().put("kind","restart-answer").put("callId",id).put("restartId",restart.optString("restartId")).put("sdp","r-ans").put("sdpType","answer"),null)
        assertTrue("remote:answer" in media.calls.drop(media.calls.indexOf("restart")))
        assertNull(c.call!!.restartId)
    }
    @Test fun noRestartOfferWhileTheServerIsAway() {
        val (c,host,ms)=setup();val (media,sched)=ms
        talking(c,host,incoming=false)
        host.up=false
        media.events!!.connectionState("FAILED")
        sched.advance(CallTiming.RESTART_FIRST_MS)
        assertFalse("restart" in media.calls)
        host.up=true
        sched.advance(CallTiming.RESTART_EVERY_MS)
        assertTrue("restart" in media.calls)
    }
    @Test fun acceptPressedOnTheNoticeBeforeTheInviteAnswersAtOnce() {
        val (c,host,ms)=setup();val (media,_)=ms
        val ref="ab".repeat(32)
        media.savedAccept=Triple(ref,now+CallTiming.RING_MS,30_000L)
        c.onSignal(peer,invite("n1"),CallNotice(ref,now+CallTiming.RING_MS,30_000,now))
        assertEquals(NativeCallController.Status.ACTIVE,c.call?.status)
        assertTrue("accept" in host.kinds())
    }
}
