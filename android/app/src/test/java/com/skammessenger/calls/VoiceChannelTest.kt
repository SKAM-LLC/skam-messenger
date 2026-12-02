package com.skammessenger.calls

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The voice channel natively (NativeVoiceChannel) against voice-channel.js's rules, with a fake page, mesh and clock. */
class VoiceChannelTest {
    private val a="A".repeat(43);private val b="B".repeat(43);private val c="C".repeat(43);private val z="Z".repeat(43)
    private var now=5_000_000L
    private inner class Sched:CallScheduler {
        val later=ArrayList<Pair<Long,Runnable>>()
        override fun post(r:Runnable) { r.run() }
        override fun postDelayed(r:Runnable,ms:Long) { later.add(now+ms to r) }
        override fun remove(r:Runnable) { later.removeAll { it.second===r } }
        fun advance(ms:Long) { val until=now+ms;while(true) { val due=later.filter { it.first<=until }.minByOrNull { it.first } ?: break;later.remove(due);now=maxOf(now,due.first);due.second.run() };now=until }
    }
    private class Mesh:VoiceMedia {
        val calls=ArrayList<String>();var events:VoiceMediaEvents?=null
        override fun listen(events:VoiceMediaEvents?) { this.events=events }
        override fun join(ice:JSONArray,done:(Result<Unit>)->Unit) { calls.add("join");done(Result.success(Unit)) }
        override fun offer(peer:String,done:(Result<String>)->Unit) { calls.add("offer:${peer.take(1)}");done(Result.success("o-sdp")) }
        override fun accept(peer:String,sdp:String,done:(Result<String>)->Unit) { calls.add("accept:${peer.take(1)}");done(Result.success("a-sdp")) }
        override fun answer(peer:String,sdp:String) { calls.add("answer:${peer.take(1)}") }
        override fun ice(peer:String,path:IcePath) { calls.add("ice:${peer.take(1)}") }
        override fun close(peer:String) { calls.add("close:${peer.take(1)}") }
        override fun leave() { calls.add("leave") }
        override fun mute(muted:Boolean) { calls.add("mute:$muted") }
        override fun foreground(on:Boolean,name:String) { calls.add("fg:$on") }
    }
    private inner class Host(override val me:String):VoiceHost {
        val sent=ArrayList<Pair<String,JSONObject>>();var last:JSONObject?=null;var audience=setOf(a,b,c)
        override fun current()=true
        override fun send(peer:String,signal:JSONObject,done:(Result<Boolean>)->Unit) { sent.add(peer to signal);done(Result.success(false)) }
        override fun audience(group:Long,done:(Set<String>?)->Unit)=done(audience)
        override fun iceServers(done:(JSONArray)->Unit)=done(JSONArray())
        override fun requestMic(done:(Boolean)->Unit)=done(true)
        override fun state(channel:JSONObject?) { last=channel }
        override fun toast(text:String,error:Boolean) {}
        override fun text(key:VoiceHost.Text)=if(key==VoiceHost.Text.CHANNEL_NAME)"канал %s" else key.name
    }
    private fun channel(me:String):Triple<NativeVoiceChannel,Host,Pair<Mesh,Sched>> {
        val host=Host(me);val mesh=Mesh();val sched=Sched()
        return Triple(NativeVoiceChannel(host,mesh,sched,{ now }),host,mesh to sched)
    }
    private fun sig(kind:String,from:NativeVoiceChannel,id:String,extra:JSONObject.()->Unit={})=JSONObject().put("call",true).put("kind",kind)
        .put("group",7L).put("session",NativeVoiceChannel.sessionOf(7)).put("id",id).apply(extra)

    @Test fun joiningTellsEveryoneItIsOpenToAtTheirPace() {
        val (v,host,ms)=channel(a);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=false)
        assertTrue("join" in mesh.calls && "fg:true" in mesh.calls)
        assertEquals(1,host.sent.size) // paced: one now
        sched.advance(NativeVoiceChannel.PACE_MS)
        assertEquals(listOf(b,c),host.sent.map { it.first })
        assertTrue(host.sent.all { it.second.optString("kind")=="voice-join" && it.second.optString("session")==NativeVoiceChannel.sessionOf(7) })
    }
    @Test fun theOneThatSortsFirstOffersTheOtherAnswers() {
        val (v,host,ms)=channel(a);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=false);sched.advance(1000)
        v.onSignal(b,sig("voice-join",v,"bbbbbbbbbbbbbbbb") { put("sentAt",now) })
        assertTrue("offer:B" in mesh.calls) // a < b: this phone offers
        sched.advance(1000)
        val offer=host.sent.last { it.second.optString("kind")=="voice-offer" }
        assertEquals(b,offer.first);assertEquals("bbbbbbbbbbbbbbbb",offer.second.optString("to"))
        // z sorts after a: z never offers to a, a offers; an offer from z is refused.
        v.onSignal(z,sig("voice-offer",v,"zzzzzzzzzzzzzzzz") { put("to",v.ch!!.id);put("sdp","x") })
        assertFalse("accept:Z" in mesh.calls)
    }
    @Test fun anOfferForAnotherJoinIsIgnored() {
        val (v,_,ms)=channel(c);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=false);sched.advance(1000)
        v.onSignal(a,sig("voice-offer",v,"aaaaaaaaaaaaaaaa") { put("to","an-older-join-id");put("sdp","x") })
        assertFalse(mesh.calls.any { it.startsWith("accept") })
        v.onSignal(a,sig("voice-offer",v,"aaaaaaaaaaaaaaaa") { put("to",v.ch!!.id);put("sdp","x") })
        assertTrue("accept:A" in mesh.calls)
    }
    @Test fun anOldJoinOrAStrangerIsRefused() {
        val (v,_,ms)=channel(a);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=false);sched.advance(1000)
        v.onSignal(b,sig("voice-join",v,"bbbbbbbbbbbbbbbb") { put("sentAt",now-NativeVoiceChannel.AGE_MS-1) })
        v.onSignal(z,sig("voice-join",v,"zzzzzzzzzzzzzzzz") { put("sentAt",now) }) // not in the audience
        assertFalse(mesh.calls.any { it.startsWith("offer") })
    }
    @Test fun someoneNotHeardFor60sIsGoneAndAStuckPairIsOfferedAgain() {
        val (v,_,ms)=channel(a);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=false);sched.advance(1000)
        v.onSignal(b,sig("voice-join",v,"bbbbbbbbbbbbbbbb") { put("sentAt",now) })
        sched.advance(NativeVoiceChannel.BEAT_MS) // not connected after 15 s: closed, then offered again
        assertTrue("close:B" in mesh.calls)
        assertTrue(mesh.calls.count { it=="offer:B" }>=2)
        sched.advance(NativeVoiceChannel.GONE_MS)
        assertTrue(v.ch!!.participants.isEmpty())
    }
    @Test fun aCallFirstAndLeavingSaysSo() {
        val (v,host,ms)=channel(a);val (mesh,sched)=ms
        v.joinChannel(7,"Офис",busy=true)
        assertNull(v.ch);assertFalse("join" in mesh.calls)
        v.joinChannel(7,"Офис",busy=false);sched.advance(1000)
        v.onSignal(b,sig("voice-join",v,"bbbbbbbbbbbbbbbb") { put("sentAt",now) })
        v.leaveChannel();sched.advance(1000)
        assertNull(v.ch);assertTrue("leave" in mesh.calls && "fg:false" in mesh.calls)
        assertEquals("voice-leave",host.sent.last().second.optString("kind"));assertNull(host.last)
    }
}
