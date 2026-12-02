package com.skammessenger.calls

import org.json.JSONArray
import org.json.JSONObject

/** The voice engine's mesh as the voice channel uses it (CallRtcPlugin voice*; a fake in VoiceChannelTest). */
internal interface VoiceMedia {
    fun listen(events:VoiceMediaEvents?)
    fun join(ice:JSONArray,done:(Result<Unit>)->Unit)
    fun offer(peer:String,done:(Result<String>)->Unit)
    fun accept(peer:String,sdp:String,done:(Result<String>)->Unit)
    fun answer(peer:String,sdp:String)
    fun ice(peer:String,path:IcePath)
    fun close(peer:String)
    fun leave()
    fun mute(muted:Boolean)
    fun foreground(on:Boolean,name:String="")
}
internal interface VoiceMediaEvents {
    fun ice(peer:String,sdpMid:String?,sdpMLineIndex:Int,candidate:String)
    fun state(peer:String,state:String)
}
/** What the channel needs besides the engine: the sealed signal channel (CallHost.send), who may be in it now, the page. */
internal interface VoiceHost {
    val me:String
    fun current():Boolean
    fun send(peer:String,signal:JSONObject,done:(Result<Boolean>)->Unit)
    /** Who the channel [group] is open to now (the space document's), or null when it cannot be told. */
    fun audience(group:Long,done:(Set<String>?)->Unit)
    fun iceServers(done:(JSONArray)->Unit)
    fun requestMic(done:(Boolean)->Unit)
    /** The page's view of the channel ({group, title, me, muted, people:[{peer, state}]}), null when none. */
    fun state(channel:JSONObject?)
    fun toast(text:String,error:Boolean=false)
    fun text(key:Text):String
    enum class Text { NO_MIC,CALL_FIRST,CHANNEL_NAME }
}

/** «Пространства»: a space's voice channel natively (2026-10-21, Kotlin port of public/js/voice-channel.js;
 * off with the call logic's switch): up to 8 people, every pair connected directly, the pair's offer made by the account that
 * sorts first (VoiceMesh.offers). Every join has an id of its own; offers, answers and paths name the id they are for. A
 * join is repeated every 20 s to who is in, someone not heard for 60 s is gone, a pair not connected 15 s after its offer is
 * offered again, at most 10 signals a second leave this phone. Main thread only (an injected scheduler in tests). */
internal class NativeVoiceChannel(private val host:VoiceHost,private val media:VoiceMedia,
                                  private val main:CallScheduler=MainScheduler(),
                                  private val wall:()->Long={ System.currentTimeMillis() }) {
    companion object {
        const val MAX=8;const val BEAT_MS=20_000L;const val GONE_MS=60_000L;const val AGE_MS=45_000L
        const val CONNECT_MS=15_000L;const val PACE_MS=100L;const val QUEUE=200
        private val ID=Regex("^[A-Za-z0-9_-]{16}$")
        fun sessionOf(group:Long)=("voice$group").padEnd(16,'0').take(32)
    }
    internal class Participant(var id:String,var seen:Long)
    internal class Link(val since:Long,var state:String)
    inner class Channel(val group:Long,val title:String,var audience:Set<String>) {
        val id=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also { java.security.SecureRandom().nextBytes(it) })
        val participants=LinkedHashMap<String,Participant>();val links=HashMap<String,Link>();val failures=HashMap<String,Int>()
        var muted=false
        val beat=object:Runnable { override fun run() {
            if(ch!==this@Channel)return
            host.audience(group) { fresh -> if(ch===this@Channel && fresh!=null)audience=fresh }
            for(peer in participants.keys)join(peer)
            reconcile();main.postDelayed(this,BEAT_MS)
        } }
    }
    var ch:Channel?=null; private set
    private var joining=false
    private var closed=false
    /** In the channel or joining it (a call meanwhile is answered busy). */
    fun busy()=ch!=null || joining
    private val queue=ArrayDeque<Pair<String,JSONObject>>()
    private var pumping=false

    init {
        media.listen(object:VoiceMediaEvents {
            override fun ice(peer:String,sdpMid:String?,sdpMLineIndex:Int,candidate:String) { main.post {
                val at=ch ?: return@post;val p=if(at.links.containsKey(peer))at.participants[peer] else null
                if(p!=null)send(peer,JSONObject().put("kind","voice-ice").put("to",p.id).put("sdpMid",sdpMid ?: JSONObject.NULL)
                    .put("sdpMLineIndex",sdpMLineIndex).put("candidate",candidate),at) } }
            override fun state(peer:String,state:String) { main.post {
                val at=ch ?: return@post;val l=at.links[peer] ?: return@post
                l.state=state
                if(state=="CONNECTED")at.failures.remove(peer)
                if(state=="FAILED") { closeLink(peer);at.failures[peer]=(at.failures[peer] ?: 0)+1 }
                if(state=="CLOSED")at.links.remove(peer)
                publish() } }
        })
    }

    // ---------- paced signals ----------
    private fun send(peer:String,data:JSONObject,at:Channel?=ch) {
        at ?: return
        if(queue.size>=QUEUE && data.optString("kind")=="voice-ice")return
        queue.addLast(peer to data.put("call",true).put("group",at.group).put("session",sessionOf(at.group)).put("id",at.id))
        pump()
    }
    private fun pump() {
        if(pumping || closed)return
        val next=queue.removeFirstOrNull() ?: return
        pumping=true
        val after={ main.postDelayed(Runnable { pumping=false;pump() },PACE_MS) }
        try { host.send(next.first,next.second) { after() } } catch(_:RuntimeException) { pumping=false } // Never stuck.
    }
    private fun join(peer:String)=send(peer,JSONObject().put("kind","voice-join").put("sentAt",wall()))

    private fun closeLink(peer:String) { val at=ch ?: return;if(at.links.remove(peer)!=null)media.close(peer) }
    /** Who this phone offers to, waits for, and lets go (VoiceMesh.plan). */
    private fun reconcile() {
        val at=ch ?: return
        val now=wall();val my=host.me
        for(peer in at.participants.keys.toList()) { val p=at.participants[peer]!!
            if(now-p.seen>GONE_MS || peer !in at.audience) { at.participants.remove(peer);closeLink(peer) } }
        val want=at.participants.keys.sorted().take(MAX-1)
        for(peer in at.links.keys.toList()) { val l=at.links[peer] ?: continue
            if(peer !in want)closeLink(peer)
            else if(l.state!="CONNECTED" && now-l.since>CONNECT_MS) { closeLink(peer);at.failures[peer]=(at.failures[peer] ?: 0)+1 } }
        for(peer in want) {
            if(at.links.containsKey(peer) || !(my<peer))continue
            val to=at.participants[peer]!!.id
            at.links[peer]=Link(now,"NEW")
            media.offer(peer) { r -> main.post { if(ch!==at)return@post
                r.onSuccess { sdp -> send(peer,JSONObject().put("kind","voice-offer").put("to",to).put("sdp",sdp),at) }.onFailure { at.links.remove(peer) } } }
        }
        publish()
    }

    // ---------- joining and leaving ----------
    /** Joins channel [group] ([title]); [busy]: a call is on. */
    fun joinChannel(group:Long,title:String,busy:Boolean) {
        if(!host.current())return
        if(busy)return host.toast(host.text(VoiceHost.Text.CALL_FIRST),true)
        if(joining)return
        if(ch!=null) { if(ch!!.group==group)return publish();leaveChannel() }
        joining=true;host.state(JSONObject().put("group",group).put("title",title).put("joining",true))
        host.audience(group) { audience -> if(!joining)return@audience
            if(audience==null) { joining=false;host.state(null);return@audience host.toast(host.text(VoiceHost.Text.NO_MIC),true) }
            host.requestMic { ok -> if(!joining)return@requestMic
                if(!ok) { joining=false;host.state(null);return@requestMic host.toast(host.text(VoiceHost.Text.NO_MIC),true) }
                host.iceServers { ice -> media.join(ice) { r -> main.post {
                    // Left or closed while it joined: the engine's channel is let go again.
                    if(!joining || closed) { if(r.isSuccess)media.leave();return@post }
                    joining=false
                    if(r.isFailure) { host.state(null);return@post host.toast(host.text(if(r.exceptionOrNull()?.message=="call-active")VoiceHost.Text.CALL_FIRST else VoiceHost.Text.NO_MIC),true) }
                    val at=Channel(group,title,audience);ch=at
                    media.foreground(true,host.text(VoiceHost.Text.CHANNEL_NAME).format(title))
                    main.postDelayed(at.beat,BEAT_MS)
                    // The first word goes to everyone the channel is open to; later ones only to who is in.
                    for(peer in audience) if(peer!=host.me)join(peer)
                    publish()
                } } }
            }
        }
    }
    fun leaveChannel() {
        joining=false
        val left=ch ?: return host.state(null)
        ch=null;main.remove(left.beat)
        for(peer in left.participants.keys)send(peer,JSONObject().put("kind","voice-leave").put("sentAt",wall()),left)
        media.leave();media.foreground(false)
        publish()
    }
    fun setMuted(muted:Boolean) { val at=ch ?: return;at.muted=muted;media.mute(muted);publish() }
    /** The page's new list of who the channel is open to (the space document changed). */
    fun setAudience(group:Long,audience:Set<String>) { val at=ch ?: return;if(at.group==group) { at.audience=audience;reconcile() } }

    // ---------- signals ----------
    /** A voice signal from [peer]: only for this channel and its session, from someone it is open to; a join not older than 45 s
     * either way; offers, answers and paths only when they name this join. */
    fun onSignal(peer:String,data:JSONObject) {
        val at=ch ?: return
        if(data.optLong("group",-1)!=at.group || data.optString("session")!=sessionOf(at.group) || peer !in at.audience || peer==host.me)return
        val id=data.opt("id") as? String ?: return
        if(!ID.matches(id))return
        val kind=data.optString("kind")
        if(kind!="voice-join" && kind!="voice-leave" && data.optString("to")!=at.id)return
        val now=wall();val known=at.participants[peer]
        val renewed=known!=null && known.id!=id
        val full=known==null && at.participants.size>=MAX-1
        when(kind) {
            "voice-join" -> {
                val sentAt=(data.opt("sentAt") as? Number)?.toLong() ?: return
                if(Math.abs(now-sentAt)>AGE_MS || full)return
                if(renewed)closeLink(peer)
                at.participants[peer]=Participant(id,now)
                if(known==null || renewed)join(peer)
                reconcile()
            }
            "voice-leave" -> { if(known?.id!=id)return;at.participants.remove(peer);at.failures.remove(peer);closeLink(peer);publish() }
            "voice-offer" -> {
                val sdp=data.opt("sdp") as? String ?: return
                if(!(peer<host.me) || full)return // Only the one that sorts first offers.
                if(renewed)closeLink(peer)
                at.participants[peer]=Participant(id,now);at.links[peer]=Link(now,"NEW")
                media.accept(peer,sdp) { r -> main.post { if(ch!==at)return@post
                    r.onSuccess { answer -> send(peer,JSONObject().put("kind","voice-answer").put("to",id).put("sdp",answer),at) }.onFailure { at.links.remove(peer) }
                    publish() } }
                publish()
            }
            "voice-answer" -> { val sdp=data.opt("sdp") as? String ?: return;if(known?.id==id && at.links.containsKey(peer))media.answer(peer,sdp) }
            "voice-ice" -> {
                val cand=data.opt("candidate") as? String ?: return
                if(full)return
                if(renewed) { closeLink(peer);at.participants[peer]=Participant(id,now) }
                media.ice(peer,IcePath(data.opt("sdpMid") as? String,data.optInt("sdpMLineIndex",0),cand))
            }
        }
    }

    private fun publish() {
        val at=ch ?: return host.state(null)
        val people=JSONArray()
        for(peer in at.participants.keys.sorted()) people.put(JSONObject().put("peer",peer)
            .put("state",when { at.links[peer]?.state=="CONNECTED" -> "connected";(at.failures[peer] ?: 0)>=2 -> "failing";else -> "connecting" }))
        host.state(JSONObject().put("group",at.group).put("title",at.title).put("muted",at.muted).put("max",MAX).put("people",people))
    }
    /** A new page of the same account: it learns the channel again. */
    fun republish()=publish()
    fun close() {
        // The leave signals go first (only while the account is still the current one), then nothing more leaves this phone.
        leaveChannel();closed=true;joining=false;queue.clear();media.listen(null)
    }
}
