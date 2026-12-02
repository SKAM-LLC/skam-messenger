package com.skammessenger.link

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.security.SecureRandom

/** The open account as the direct link sees it (set by NativeTextPlugin while an account is open, cleared at its lock). */
internal object LinkHost {
    interface Source {
        /** The accounts this phone may meet nearby: its contacts. Off Main. */
        fun peers():List<String>
        /** The accounts with a way chosen, cheaply (a kept list); null: not known here - [peers] and their ways instead. */
        fun chosen():List<String>? = null
        /** The pair keys with their devices (NativeDmRuntime.linkKeys). Off Main; the caller wipes them. */
        fun keys(peers:List<String>):Map<Pair<String,String>,ByteArray>
        /** Runs [task] on the account's operations thread (false when it is shut). */
        fun run(task:Runnable):Boolean
        /** Off Main: the link key halves this phone owes its contacts, sent (NativeDmRuntime.tellLinks). */
        fun answerOwed() {}
        /** Off Main: those of [peers] whose way lets messages go over the direct link, with that way (LinkMode's code). */
        fun modes(peers:List<String>):Map<String,Long> = emptyMap()
        /** Off Main: an attachment's sealed box from [account]'s phone over the link, its SHA-256 checked against [id]: kept. */
        fun keepBox(account:String,id:String,kind:String,box:ByteArray) {}
        /** Off Main, test builds' probe: the text lanes as text. */
        fun workers():String = ""
        /** Off Main: the other phone kept a copy over the link - the outgoing lane settles it, the chat shows it delivered. */
        fun delivered() {}
        /** Off Main: the queued messages' copies for [account]'s devices, over the link (it has just come into range). */
        fun flush(account:String) {}
        /** Off Main (the gateway): the queued messages' copies for contacts' devices not met here, offered to be carried (this
         * phone has no line to the server now). */
        fun relayPending() {}
        /** Off Main: a chat envelope [account]'s device [device] handed over the link, kept (NativeDmRuntime.receiveLinked); its
         * envelope id to acknowledge over the link. Throws when it was not kept. */
        fun receive(account:String,device:String,envelopeText:String,sig:String):String = throw UnsupportedOperationException()
        /** Off Main: what this account takes from [account] now - bits 1 messages, 2 photos and files,
         * 4 voice (0 for a blocked one) - from its own kept choice; null when no choice is kept here (nothing is said then). */
        fun permitsFor(account:String):Int? = null
        /** Off Main: [account]'s phone said what it takes from this account ([bits] as above): kept for the attachments. */
        fun keepPermits(account:String,bits:Int) {}
        /** Main: a call signal [account]'s phone sealed for this account and sent over
         * the link (UTF-8 JSON {ciphertext, nonce}, the box the server would relay): opened as the server's would be. */
        fun callSignal(account:String,box:ByteArray) {}
        /** Off Main: a group envelope [account]'s device [device] handed over the
         * link, kept (NativeDmRuntime.receiveLinkedGroup); its envelope id to acknowledge, empty when it was not kept. */
        fun receiveGroup(account:String,device:String,envelopeText:String,sig:String):String = ""
        /** Off Main: this device's halves for [peers]' devices whose half came,
         * sealed for one connection (LinkProof.answer). */
        fun answers(peers:List<String>,role:Int,transcript:ByteArray):List<ByteArray> = emptyList()
        /** Off Main: halves the other phone handed over the link kept for this device's unanswered ones; how many. */
        fun takeAnswers(peers:List<String>,role:Int,transcript:ByteArray,entries:List<ByteArray>):Int = 0
        /** Off Main: whether a contact with a direct way chosen has not answered this device's half yet. */
        fun waiting(peers:List<String>):Boolean = false
        /** Off Main: this account and this device (a pair made in person names them). */
        fun self():Pair<String,String>? = null
        /** Any thread: [plain] sealed for the server's gateway key (crypto_box_seal); null: none. */
        fun gateSeal(plain:ByteArray):ByteArray? = null
        /** Off Main (the gateway): a box another phone sealed for the server, handed to it by this account: "ok" or "duplicate"
         * (taken), "refused" (the box itself refused: never taken), null (not now - no line, this account's own limit - later). */
        fun gateway(sealed:ByteArray):String? = null
        /** Any thread: this account's line to the server is up and signed in now (a hint). */
        fun online():Boolean = false
        /** Runs [task] where server requests wait (not the account's operations thread: a slow line must not hold the chats). */
        fun runAsk(task:Runnable):Boolean = run(task)
        /** Off Main: a pair made in person kept - [peer]'s [device], this phone's half and theirs - with a direct way. */
        fun keepPair(peer:String,device:String,mine:ByteArray,theirs:ByteArray) { throw UnsupportedOperationException() }
    }
    @Volatile var source:Source?=null
    private val main=Handler(Looper.getMainLooper())
    private val answer=Runnable { source?.let { s -> s.run(Runnable { s.answerOwed() }) } }
    /** A contact device's half came that this phone has not answered (NativeDmMessageFlow, inside its receive): answered a
     * moment later, once that receive committed, on the account's operations thread. Several at once make one answer. */
    fun owed() { main.removeCallbacks(answer);main.postDelayed(answer,1500) }
    /** Told on Main whenever a pair key half was kept (a pair may be whole now): the app may start the link (NativeTextPlugin). */
    @Volatile var onChange:(()->Unit)?=null
    fun changed() { NearbyLink.forgive();main.post { onChange?.invoke() } }
}

/**
 * Links without the internet: who is on the other end of a Nearby connection. Over each
 * new connection: HELLO (this side's nonce), then PROOF (a LinkProof tag per pair key this phone holds); the other side's tags
 * name it among this phone's contacts' devices, or nobody (a stranger: disconnected, having learned nothing). Step 3: to an
 * identified contact's device the chat envelopes signed for it (LinkCourier), each acknowledged once kept. Frames: 1 HELLO +
 * nonce, 2 PROOF + tags, 3 ENVELOPE + signature length (1 byte) + signature + envelope, 4 ACK + envelope id, 5 BOX (a part
 * of an attachment), 6 PERMITS + 1 byte, 7 ANSWER + sealed halves, 9 CALL + a call signal sealed for the receiving account, 10 GROUP + signature length
 * (1 byte) + signature + a group envelope (stage 2b, groups nearby; acknowledged with ACK as the envelopes), 11 RELAY + a
 * carried packet (stage 3а, LinkRelay: an envelope for a contact not met, carried on by the contacts met). Main thread, the
 * keys and the vault off it.
 */
internal object LinkSession {
    private const val HELLO:Byte=1
    private const val PROOF:Byte=2
    private const val ENVELOPE:Byte=3
    private const val ACK:Byte=4
    /** 5 + id (43 ASCII) + kind (1 byte) + total (4) + offset (4) + bytes: a part of an attachment's sealed box. */
    private const val BOX:Byte=5
    private const val PERMITS:Byte=6
    private const val ANSWER:Byte=7
    private const val MAX_ANSWERS=16
    private const val PAIR:Byte=8
    private const val CALL:Byte=9
    private const val GROUP:Byte=10
    private const val RELAY:Byte=11
    /** Stage 3а: the packets this phone carries (its own for contacts not met, and others' when it carries for them). */
    private val relay=LinkRelay.Store()
    /** How long a code shown or scanned in person is looked for. */
    private const val PAIRING_MS=3*60_000L
    /** A code shown here or scanned from [peer]'s phone - its [secret] and this phone's
     * fresh [half] for the pair - good until [until] (elapsed time). */
    private class Pairing(val peer:String,val secret:ByteArray,val half:ByteArray,val until:Long) { fun wipe() { secret.fill(0);half.fill(0) } }
    /** Written on Main, read anywhere (the plugin asks whether the link is wanted off it). */
    @Volatile private var pairings:List<Pairing> = emptyList()
    /** Main: a code for [peer] shown here or scanned from its phone. For [PAIRING_MS] every phone met is sent this phone's half
     * under it (only the phone with the code opens it), and the half that comes back under it - from [peer]'s account only -
     * makes the pair (LinkHost.Source.keepPair). */
    fun pairWith(peer:String,secret:ByteArray) {
        val now=SystemClock.elapsedRealtime()
        // One code a contact: the one on the screen, or the one scanned last (a sheet opened again makes a new one).
        val (gone,kept)=pairings.partition { it.until<now || it.peer==peer }
        gone.forEach { it.wipe() }
        pairings=kept+Pairing(peer,secret.copyOf(),ByteArray(32).also { SecureRandom().nextBytes(it) },now+PAIRING_MS)
        NearbyLink.forgive()
        // Phones met already and not known yet: told at once, and what they sent before is opened with it.
        sides.forEach { (endpoint,side) -> if(side.who==null) { sendPairs(endpoint,side);pairIn(endpoint,side) } }
    }
    /** Whether a code shown or scanned in person is being looked for now (the link runs for it). Any thread. */
    fun pairingActive():Boolean { val now=SystemClock.elapsedRealtime();return pairings.any { it.until>=now } }
    private const val BOX_PART=30_000
    private const val BOX_MAX=12*1024*1024+64
    private val BOX_KINDS=listOf("photo","voice","gif","file")
    private val MEDIA_ID=Regex("[A-Za-z0-9_-]{43}")
    /** A box coming in parts from one connection (at most two at once). */
    private class Incoming(val kind:String,val bytes:ByteArray) { val got=java.util.BitSet();var count=0
        val parts get()=(bytes.size+BOX_PART-1)/BOX_PART }
    private val ENVELOPE_ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private const val MAX_TAGS=2000
    /** A phone that has not proved itself a contact by then is dropped. */
    private const val PROVE_MS=20_000L
    interface Listener { fun identified(endpoint:String,peer:String,device:String) {}; fun refused(endpoint:String) {} }
    private class Side(val token:ByteArray) {
        val mine=ByteArray(LinkProof.NONCE).also { SecureRandom().nextBytes(it) }
        var theirs:ByteArray?=null
        var keys:Map<Pair<String,String>,ByteArray>?=null
        var proof:ByteArray?=null
        var who:Pair<String,String>?=null
        /** Carried packets from this side in the current minute (review 2026-11-27: each is checked against every pair key on
         * Main, so a contact streaming them is cut off for the minute). */
        var relayMinute=0L
        var relayFrames=0
        /** A PERMITS frame that came before this side was identified (the keys load off Main): applied once it is. */
        var permits:Int?=null
        /** The accounts this phone may meet, as read with the keys. */
        var peers:List<String>?=null
        /** This side's answers went (or none were owed): the next PROOF goes alone. */
        var answered=false
        /** Answers went out: the other phone may prove itself again once it kept one, so it is not dropped for its first PROOF. */
        var answering=false
        /** An ANSWER frame that came before the nonce or the keys; one being kept off Main. */
        var answerFrame:ByteArray?=null
        var taking=false
        var proofs=0
        /** This account and device as read with the keys (a pair made in person names them). */
        var self:Pair<String,String>?=null
        /** The codes whose half went to this phone; the other side's sealed halves not opened yet (a code scanned a moment later
         * opens them: 2026-11-12, the phone showing its code had sent its half before the other one scanned it); one being
         * kept off Main. */
        val paired=HashSet<Pairing>()
        val pairEntries=ArrayList<ByteArray>()
        var pairing=false
        val boxes=HashMap<String,Incoming>()
        fun wipe() { keys?.values?.forEach { it.fill(0) };keys=null;token.fill(0);boxes.values.forEach { it.bytes.fill(0) };boxes.clear() }
    }
    private val main=Handler(Looper.getMainLooper())
    private val sides=HashMap<String,Side>()
    private var listener:Listener?=null
    private var context:Context?=null
    /** The contacts whose way allows the direct link, with that way (read with the keys; [allow] when someone changes it). */
    /** Every endpoint identified this run and whose device it was: a device met again under a new endpoint makes its old one
     * stale (NearbyLink.stale). */
    private val met=LinkedHashMap<String,Pair<String,String>>()
    @Volatile private var modes:Map<String,Long> = emptyMap()
        set(value) { field=value;NearbyLink.lowByDefault=value.isNotEmpty() && value.values.all { it==BLUETOOTH }
            // SKAM's own channels run while some contact's way needs them.
            LinkChannels.want(bluetooth=value.values.any { it==BLUETOOTH },wifi=value.values.any { it==WIFI }) }
    private val allowed get()=modes.keys
    /** The ways were read this run: until then a «Только …» contact is not told from one without a way (no box is made). */
    @Volatile private var modesRead=false
    fun allow(account:String,code:Long?) { synchronized(this) { modes=if(code!=null)modes+(account to code) else modes-account }
        if(code!=null)NearbyLink.forgive()
        main.post {
            // Another way for a contact reached now: off Bluetooth only, and «Только Wi-Fi» moves its connection to Wi-Fi.
            val reached=sides.filter { it.value.who?.first==account }.keys
            if(code!=BLUETOOTH)reached.filter(LinkChannels::isNearby).forEach { NearbyLink.notLow(it) }
            if(code==WIFI)reached.forEach { wifiCheck(it) }
            // «Только Bluetooth» chosen while the connection is on Wi-Fi: made again on Bluetooth only.
            if(code==BLUETOOTH)context?.let { ctx -> reached.filter { LinkChannels.isNearby(it) && LinkChannels.quality(it)>=3 }.forEach { NearbyLink.lowPowerAgain(ctx,it) } }
            publish() } }
    /** In 5 s: [endpoint]'s contact is «Только Wi-Fi» and its connection is still on Bluetooth - made again the ordinary way. */
    private fun wifiCheck(endpoint:String) { main.postDelayed({
        val who=sides[endpoint]?.who ?: return@postDelayed
        if(modes[who.first]==WIFI && LinkChannels.isNearby(endpoint) && LinkChannels.quality(endpoint)<3)context?.let { NearbyLink.highPowerAgain(it,endpoint) } },5_000) }
    /** Whether [endpoint]'s medium is the one [account]'s way asks: «Только Bluetooth» below Wi-Fi, «Только Wi-Fi» on it. */
    private fun mediumFits(account:String,endpoint:String):Boolean {
        val q=LinkChannels.quality(endpoint)
        return when(modes[account]) { BLUETOOTH->q<3;WIFI->q>=3;else->true }
    }
    private const val BLUETOOTH=2L
    private const val WIFI=3L
    /** Some contact's way is «Только Bluetooth» or «Только Wi-Fi»: its messages never go through the server, so the link is
     * needed in the background even with the internet there. */
    fun strict():Boolean = modes.values.any { it==BLUETOOTH || it==WIFI }
    /** How near [account]'s phone is, 1-4 bars (LinkSignal), the best of its identified devices; null
     * when none is heard. Main. */
    fun bars(account:String):Int? = sides.entries.filter { it.value.who?.first==account }
        .mapNotNull { LinkChannels.nameOf(it.key)?.let(LinkSignal::bars) }.maxOrNull()
    /** The contact devices identified now: endpoint → (account, device). */
    fun known():Map<String,Pair<String,String>> = sides.filterValues { it.who!=null }.mapValues { it.value.who!! }

    /** Whether the link runs now (started, not stopped). */
    @Volatile var running=false
        private set
    fun start(context:Context,listener:Listener?=null) {
        this.context=context.applicationContext;this.listener=listener;running=true
        LinkCourier.sink=LinkCourier.Sink { account,device,id,text,sig,quiet -> offer(account,device,id,text,sig,quiet) }
        LinkCourier.boxSink=LinkCourier.BoxSink { account,id,kind,box -> offerBox(account,id,kind,box) }
        LinkCourier.groupSink=LinkCourier.GroupSink { devices,text,sig -> offerGroup(devices,text,sig) }
        LinkCourier.offline={ LinkHost.source?.online()==false }
        // The ways are read 4 s after the start. Until then no contact is allowed: nothing is offered over the link that early.
        main.postDelayed({ if(running) LinkHost.source?.let { s -> s.run(Runnable { s.answerOwed();runCatching { s.modes(s.chosen() ?: s.peers()) }.onSuccess { modes=it;modesRead=true } }) } },4_000)
        LinkChannels.start(context,object:NearbyLink.Listener {
            override fun connected(endpoint:String,token:ByteArray) {
                val side=Side(token);sides[endpoint]?.wipe();sides[endpoint]=side
                LinkChannels.send(context,byteArrayOf(HELLO)+side.mine,listOf(endpoint))
                load(endpoint,side)
                deadline(endpoint,side)
            }
            override fun disconnected(endpoint:String) { sides.remove(endpoint)?.wipe();publish() }
            override fun bandwidth(endpoint:String,quality:Int) { val who=sides[endpoint]?.who ?: return
                // «Только Bluetooth» moved to Wi-Fi by Nearby: the connection again, on Bluetooth only.
                if(modes[who.first]==BLUETOOTH && quality>=3 && LinkChannels.isNearby(endpoint) && this@LinkSession.context?.let { NearbyLink.lowPowerAgain(it,endpoint) }==true)return
                // Now on a medium the contact's way allows (Wi-Fi gone, back on Bluetooth): what waited for it goes.
                val fitted=who in LinkCourier.near
                publish()
                if(!fitted && who in LinkCourier.near)LinkHost.source?.let { s -> s.run(Runnable { runCatching { s.flush(who.first) } }) } }
            override fun received(endpoint:String,bytes:ByteArray) {
                val side=sides[endpoint] ?: return
                if(bytes.isEmpty())return
                when(bytes[0]) {
                    HELLO -> if(bytes.size==1+LinkProof.NONCE && side.theirs==null) { side.theirs=bytes.copyOfRange(1,bytes.size);prove(endpoint,side);take(endpoint,side);pairIn(endpoint,side) }
                    PAIR -> if(bytes.size>1 && (bytes.size-1)%LinkProof.PAIRED==0 && (bytes.size-1)/LinkProof.PAIRED<=4 && side.who==null) {
                        for(i in 0 until (bytes.size-1)/LinkProof.PAIRED)side.pairEntries.add(bytes.copyOfRange(1+i*LinkProof.PAIRED,1+(i+1)*LinkProof.PAIRED))
                        while(side.pairEntries.size>16)side.pairEntries.removeAt(0)
                        pairIn(endpoint,side) }
                    // Again (at most 3 times) while unknown: a phone that kept an answer proves itself with the new key.
                    PROOF -> if((bytes.size-1)%LinkProof.TAG==0 && (bytes.size-1)/LinkProof.TAG<=MAX_TAGS && side.who==null && side.proofs<3) {
                        side.proofs++;side.proof=bytes.copyOfRange(1,bytes.size);check(endpoint,side) }
                    ANSWER -> if(bytes.size>1 && (bytes.size-1)%LinkProof.ANSWER==0 && (bytes.size-1)/LinkProof.ANSWER<=MAX_ANSWERS &&
                        side.who==null && side.answerFrame==null && !side.taking) { side.answerFrame=bytes;take(endpoint,side) }
                    ENVELOPE -> envelope(endpoint,side,bytes)
                    GROUP -> envelope(endpoint,side,bytes,group=true)
                    RELAY -> relayIn(side,bytes)
                    BOX -> box(side,bytes)
                    PERMITS -> if(bytes.size==2 && (bytes[1].toInt() and 0xff) in 0..7) {
                        val bits=bytes[1].toInt() and 0xff;val who=side.who
                        if(who==null)side.permits=bits else keepPermits(who.first,bits) }
                    // Only from a contact whose way this phone chose (the link's consent), as the envelopes.
                    CALL -> { val who=side.who
                        if(who!=null && who.first in allowed && bytes.size>1)LinkHost.source?.let { s -> runCatching { s.callSignal(who.first,bytes.copyOfRange(1,bytes.size)) } } }
                    ACK -> { val id=String(bytes,1,bytes.size-1,Charsets.US_ASCII);val who=side.who
                        if(who!=null && ENVELOPE_ID.matches(id) && LinkCourier.delivered(id,who.first,who.second)) {
                            android.util.Log.i("SKAMLINK","kept over the link: $id")
                            LinkHost.source?.let { s -> s.run(Runnable { runCatching { s.delivered() } }) } }
                        // A group envelope that device kept (stage 2b): not handed to it again while the group lane retries.
                        else if(who!=null && ENVELOPE_ID.matches(id))LinkCourier.groupDelivered(id,who.first,who.second) }
                }
            }
        })
    }
    fun stop(context:Context) { running=false;modesRead=false;LinkCourier.carried=emptySet();LinkCourier.offline={ false };synchronized(met) { met.clear() };LinkCourier.sink=null;LinkCourier.boxSink=null;LinkCourier.groupSink=null;relay.clear();LinkChannels.stop(context);sides.values.forEach { it.wipe() };sides.clear();listener=null;publish() }
    /** The identified devices whose contact allows the link, for LinkCourier (main thread). */
    private fun publish() {
        val shown=sides.entries.mapNotNull { (endpoint,side) -> side.who?.takeIf { it.first in allowed && mediumFits(it.first,endpoint) }?.let { endpoint to it } }
        LinkCourier.near=shown.map { it.second }.toSet()
        // Nearby's bandwidth: 3 is Wi-Fi (a shared network, Wi-Fi Direct or Aware), below it Bluetooth.
        LinkCourier.media=shown.groupBy({ it.second.first },{ LinkChannels.quality(it.first) }).mapValues { (_,q) -> if(q.any { it>=3 })"wifi" else "bluetooth" }
        LinkCourier.changed()
    }

    /** On the flow's thread: the envelope to [account]'s device [device] over the link when that device is identified here now
     * and the contact's way allows it. */
    private fun offer(account:String,device:String,id:String,text:String,sig:String,quiet:Boolean=false):Boolean {
        // A contact with no direct way: never over the link to it, but its box for the server may go with a contact met.
        if(account !in allowed) { if(!quiet)main.post { relayOwn(account,device,id,text,sig,false) };return false }
        val s=sig.toByteArray(Charsets.US_ASCII);val e=text.toByteArray(Charsets.UTF_8)
        if(s.size !in 1..255 || 2+s.size+e.size>NearbyLink.BYTES_MAX)return false
        val frame=byteArrayOf(ENVELOPE,s.size.toByte())+s+e
        main.post {
            val reached=sides.entries.filter { it.value.who==(account to device) }.map { it.key }
            // Stage 3а: that device is not met - the contacts that are carry it on.
            if(reached.isEmpty()) { relayOwn(account,device,id,text,sig,quiet);return@post }
            val ctx=context ?: return@post
            // «Только Bluetooth» / «Только Wi-Fi»: only on that medium (SKAM's own channel first); otherwise it waits.
            val endpoint=reached.sortedBy { if(LinkChannels.isNearby(it))1 else 0 }.firstOrNull { mediumFits(account,it) }
                ?: run { android.util.Log.i("SKAMLINK","not on this medium: $id");return@post }
            if(LinkChannels.send(ctx,frame,listOf(endpoint))>0)android.util.Log.i("SKAMLINK","sent over the link: $id")
        }
        return true
    }
    /** Any thread: a sealed call signal ([box], see LinkHost.Source.callSignal) to
     * [account]'s devices identified here on Wi-Fi, one connection a device (SKAM's own channel first). The call itself needs an
     * IP network between the phones, so never over Bluetooth: false when [account] is not reached on Wi-Fi now. */
    fun sendCall(account:String,box:ByteArray):Boolean {
        if(account !in allowed || LinkCourier.media[account]!="wifi" || box.isEmpty() || 1+box.size>NearbyLink.BYTES_MAX)return false
        val frame=byteArrayOf(CALL)+box
        main.post {
            val ctx=context ?: return@post
            val targets=sides.entries.filter { it.value.who?.first==account && LinkChannels.quality(it.key)>=3 }
                .groupBy { it.value.who?.second }.values.mapNotNull { e -> e.minByOrNull { if(LinkChannels.isNearby(it.key))1 else 0 }?.key }
            if(targets.isNotEmpty() && LinkChannels.send(ctx,frame,targets)>0)android.util.Log.i("SKAMLINK","call signal over the link")
        }
        return true
    }
    /** Main (stage 3а): the envelope [id] for [account]'s device [device], not met here, as a packet for the contacts met to
     * carry - its route tag from the pair key this phone shares with that device, or a blind one (LinkRelay.blind) with only
     * the box for the server when there is none. Only while this phone has no line to the server (review 2026-11-27: with one
     * the server delivers it, and carriers handing it over would only tell the server who was near this phone), and once for
     * each envelope while its packet is still carried. */
    private fun relayOwn(account:String,device:String,id:String,text:String,sig:String,quiet:Boolean) {
        if(!modesRead || sides.values.none { it.who!=null })return
        val source=LinkHost.source ?: return
        if(runCatching { source.online() }.getOrDefault(false))return
        val now=System.currentTimeMillis()
        ownRelayed.entries.removeIf { it.value.second<=now }
        ownRelayed[id]?.let { if(relay.keeps(it.first))return }
        val key=sides.values.firstNotNullOfOrNull { it.keys?.get(account to device) }
        val expiresAt=now+LinkRelay.TTL_MS
        // Version 2: the envelope sealed for that device - a carrier no longer reads who writes to whom - and,
        // beside it, a box for the server that a carrier with the internet hands over (the gateway): for every contact but one
        // whose way is «Только Bluetooth» / «Только Wi-Fi» (its messages never go through the server), and not for a quiet send
        // (a read mark wakes nobody). Phones 2026-11-27: «Авто» is no longer offered, so the gateway was out of reach - a
        // contact with no pair key gets a blind packet that only the server's box makes useful.
        val strict=modes[account]==BLUETOOTH || modes[account]==WIFI
        val gate=if(quiet || strict)null else runCatching { source.gateSeal(LinkRelay.gatePlain(sig,text,now)) }.getOrNull()
        val (tag,body)=if(key!=null) LinkRelay.tag(key).let { t -> t to (LinkRelay.seal(key,t,expiresAt,sig,text) ?: return) }
            else if(gate!=null) LinkRelay.blind(sig,text) ?: return else return
        var p=LinkRelay.Packet(tag,LinkRelay.MAX_HOPS-1,expiresAt,body,gate)
        if(p.gate!=null && key!=null && LinkRelay.encode(p)==null)p=p.withoutGate()
        if(LinkRelay.encode(p)==null || !relay.accept(p,null))return
        android.util.Log.i("SKAMLINK","own packet to carry: ${if(key!=null)"sealed" else "blind"}${if(gate!=null)" + box" else ""}")
        ownRelayed[id]=p.id to expiresAt
        while(ownRelayed.size>LinkRelay.STORE_COUNT)ownRelayed.remove(ownRelayed.keys.first())
        LinkCourier.carried=ownRelayed.keys.toSet()
        carry()
    }
    /** Main: this phone's own envelopes now carried - envelope id to (packet id, expiry). */
    private val ownRelayed=LinkedHashMap<String,Pair<String,Long>>()
    /** Main (stage 3а): what this phone carries goes to every contact met (whose way allows the link) that has not had it. */
    private fun carry() {
        val ctx=context ?: return
        for((endpoint,side) in sides) { val who=side.who ?: continue
            if(who.first !in allowed)continue
            val due=relay.due(who.first+"/"+who.second)
            for(p in due) LinkRelay.encode(p)?.let { LinkChannels.send(ctx,byteArrayOf(RELAY)+it,listOf(endpoint)) }
            if(due.isNotEmpty())android.util.Log.i("SKAMLINK","carried to a contact: ${due.size}") }
    }
    /** Main (stage 3а): a carried packet from a contact met. A tag one of this phone's pair keys recognises makes it an envelope
     * from that pair's device, kept as one over the link (not once it is out of time); any other is carried on - one hop fewer -
     * when this phone carries for its contacts (LinkRelay.enabled). With a line to the server it goes there first, and on to
     * the contacts only when the server did not take it. */
    private fun relayIn(side:Side,bytes:ByteArray) {
        val who=side.who ?: return
        if(who.first !in allowed)return
        val minute=System.currentTimeMillis()/60_000L
        if(side.relayMinute!=minute) { side.relayMinute=minute;side.relayFrames=0 }
        if(++side.relayFrames>RELAY_PER_MINUTE)return
        val p=LinkRelay.decode(bytes,1) ?: return
        if(relay.seen(p.id))return
        val keys=side.keys ?: return
        val pair=keys.entries.firstOrNull { (_,k) -> LinkRelay.matches(k,p.tag) }
        if(pair!=null) {
            relay.markSeen(p.id)
            if(p.expiresAt+LinkRelay.SKEW_MS<=System.currentTimeMillis())return
            val mine=pair.key
            val (sig,envelope)=LinkRelay.open(pair.value,p.tag,p.expiresAt,p.body) ?: return
            val source=LinkHost.source ?: return
            source.run(Runnable {
                runCatching { source.receive(mine.first,mine.second,envelope,sig) }
                    .onSuccess { android.util.Log.i("SKAMLINK","received through a contact: $it") }
                    .onFailure { android.util.Log.i("SKAMLINK","carried, not kept: ${it.javaClass.simpleName}") }
            })
            return
        }
        val ctx=context ?: return
        if(p.hops<=0 || !LinkRelay.enabled(ctx))return
        if(relay.accept(p.next(),who.first+"/"+who.second)) {
            android.util.Log.i("SKAMLINK","carrying for a contact")
            if(p.gate!=null && runCatching { LinkHost.source?.online() }.getOrNull()==true)gatewayNow() else carry()
        }
    }
    /** Main: the boxes for the server this phone carries for its contacts go to the server
     * through its own line - only while it carries for them (LinkRelay.enabled). Taken (or refused for good): nothing more to
     * carry; no line now: offered again at the next packet or line (gatewayRetry). */
    private fun gatewayNow() {
        val ctx=context ?: return
        if(!running || !LinkRelay.enabled(ctx))return
        val source=LinkHost.source ?: return
        val due=relay.forGateway().take(GATEWAY_RUN)
        if(due.isEmpty()) { carry();return }
        // Review 2026-11-27: taken - nothing more to carry; the box refused - the box goes, the envelope is carried on; not now
        // (no line, this account's limit) - this and the rest wait for the next packet or line. Then what is left goes on.
        val went=source.runAsk(Runnable {
            var stop=false
            for(p in due) {
                val r=if(stop)null else runCatching { source.gateway(p.gate!!) }.getOrNull()
                if(r==null)stop=true else android.util.Log.i("SKAMLINK","handed to the server for a contact: $r")
                main.post { when(r) { "ok","duplicate"->relay.delivered(p.id);"refused"->relay.dropGate(p.id);else->relay.gatewayLater(p.id) } }
            }
            main.post { carry() }
        })
        if(!went) { due.forEach { relay.gatewayLater(it.id) };carry() }
    }
    private const val GATEWAY_RUN=50
    private const val RELAY_PER_MINUTE=60
    /** Main: this phone's line to the server is up again - what it carries for its contacts goes to the server now. */
    fun gatewayRetry() { if(running)gatewayNow() }
    /** The group lane's thread (stage 2b): a signed group envelope to each of [devices] identified here now whose contact's way
     * allows the link, one connection a device (SKAM's own channel first). How many devices it was handed to. */
    private fun offerGroup(devices:Set<Pair<String,String>>,text:String,sig:String):Int {
        val s=sig.toByteArray(Charsets.US_ASCII);val e=text.toByteArray(Charsets.UTF_8)
        if(s.size !in 1..255 || 2+s.size+e.size>NearbyLink.BYTES_MAX)return 0
        val reached=LinkCourier.near.filter { it in devices && it.first in allowed }
        if(reached.isEmpty())return 0
        val frame=byteArrayOf(GROUP,s.size.toByte())+s+e
        main.post {
            val ctx=context ?: return@post
            val targets=sides.entries.filter { (endpoint,side) -> side.who.let { it!=null && it in devices && it.first in allowed && mediumFits(it.first,endpoint) } }
                .groupBy { it.value.who }.values.mapNotNull { e2 -> e2.minByOrNull { if(LinkChannels.isNearby(it.key))1 else 0 }?.key }
            if(targets.isNotEmpty() && LinkChannels.send(ctx,frame,targets)>0)android.util.Log.i("SKAMLINK","group envelope over the link: ${targets.size}")
        }
        return reached.size
    }
    /** On the text thread: [box] to every identified device of [account] (whose way allows the link), in parts. */
    private fun offerBox(account:String,id:String,kind:String,box:ByteArray):Boolean {
        if(account !in allowed || !MEDIA_ID.matches(id) || kind !in BOX_KINDS || box.isEmpty() || box.size>BOX_MAX)return false
        val head=id.toByteArray(Charsets.US_ASCII)+byteArrayOf(BOX_KINDS.indexOf(kind).toByte())
        val frames=ArrayList<ByteArray>()
        var offset=0
        while(offset<box.size) {
            val n=minOf(BOX_PART,box.size-offset)
            frames.add(byteArrayOf(BOX)+head+int4(box.size)+int4(offset)+box.copyOfRange(offset,offset+n));offset+=n
        }
        main.post {
            val targets=sides.entries.filter { it.value.who?.first==account && mediumFits(account,it.key) }.map { it.key }
            val ctx=context
            if(targets.isEmpty() || ctx==null)return@post
            for(f in frames)LinkChannels.send(ctx,f,targets)
            android.util.Log.i("SKAMLINK","box over the link: $id (${box.size} bytes, ${frames.size} parts)")
        }
        return true
    }
    private fun int4(v:Int)=byteArrayOf((v ushr 24).toByte(),(v ushr 16).toByte(),(v ushr 8).toByte(),v.toByte())
    private fun int4(b:ByteArray,at:Int)=((b[at].toInt() and 0xff) shl 24) or ((b[at+1].toInt() and 0xff) shl 16) or
        ((b[at+2].toInt() and 0xff) shl 8) or (b[at+3].toInt() and 0xff)
    /** A part of an attachment's box from an identified contact: gathered; the whole box, its SHA-256 equal to its id, is kept off
     * Main. Anything else - a stranger, a wrong size or place, a third box at once - is dropped. */
    private fun box(side:Side,bytes:ByteArray) {
        val who=side.who ?: return
        if(bytes.size<1+43+1+8+1)return
        val id=String(bytes,1,43,Charsets.US_ASCII);val kind=BOX_KINDS.getOrNull(bytes[44].toInt()) ?: return
        val total=int4(bytes,45);val offset=int4(bytes,49);val n=bytes.size-53
        if(!MEDIA_ID.matches(id) || total !in 1..BOX_MAX || offset<0 || offset%BOX_PART!=0 || offset+n>total ||
            n!=minOf(BOX_PART,total-offset))return
        val box=side.boxes[id] ?: run { if(side.boxes.size>=2)return;Incoming(kind,ByteArray(total)).also { side.boxes[id]=it } }
        if(box.bytes.size!=total || box.kind!=kind)return
        val index=offset/BOX_PART
        if(box.got[index])return
        System.arraycopy(bytes,53,box.bytes,offset,n);box.got.set(index);box.count++
        if(box.count<box.parts)return
        side.boxes.remove(id)
        val whole=box.bytes
        val digest=android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(whole),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        if(digest!=id) { whole.fill(0);android.util.Log.i("SKAMLINK","box refused: $id");return }
        val source=LinkHost.source ?: run { whole.fill(0);return }
        val accepted=source.run(Runnable { try { source.keepBox(who.first,id,kind,whole);android.util.Log.i("SKAMLINK","box kept: $id") }
            catch(e:Throwable) { android.util.Log.i("SKAMLINK","box not kept: ${e.javaClass.simpleName}") } finally { whole.fill(0) } })
        if(!accepted)whole.fill(0)
    }
    /** A chat envelope from an identified contact's device: kept off Main (the vault checks it is that device's, signed and
     * readable), then acknowledged over the link. From anyone else: ignored. */
    private fun envelope(endpoint:String,side:Side,bytes:ByteArray,group:Boolean=false) {
        val who=side.who ?: return
        if(group && who.first !in allowed) { android.util.Log.i("SKAMLINK","group envelope from a contact without a direct way: left");return }
        val n=if(bytes.size>2)bytes[1].toInt() and 0xff else return
        if(n==0 || bytes.size<=2+n)return
        val sig=String(bytes,2,n,Charsets.US_ASCII);val text=String(bytes,2+n,bytes.size-2-n,Charsets.UTF_8)
        val source=LinkHost.source ?: return
        source.run(Runnable {
            val id=try { if(group)source.receiveGroup(who.first,who.second,text,sig) else source.receive(who.first,who.second,text,sig) }
                catch(e:Throwable) { android.util.Log.i("SKAMLINK","not kept: ${e.javaClass.simpleName} ${e.message}");return@Runnable }
            if(id.isEmpty())return@Runnable
            android.util.Log.i("SKAMLINK","received over the link: $id")
            main.post { val ctx=context;if(ctx!=null && sides[endpoint]===side)LinkChannels.send(ctx,byteArrayOf(ACK)+id.toByteArray(Charsets.US_ASCII),listOf(endpoint)) }
        })
    }

    /** This phone's pair keys, read off Main once a connection. */
    private fun load(endpoint:String,side:Side) {
        val source=LinkHost.source
        if(source==null) { android.util.Log.i("SKAMLINK","no account open: $endpoint stays unknown");return }
        val accepted=source.run(Runnable {
            // The kept list of chosen ways (2026-11-26: not every contact's and chat's way read again at each connection).
            val peers=runCatching { source.chosen() ?: source.peers() }.getOrDefault(emptyList())
            val keys=runCatching { source.keys(peers) }.getOrElse { android.util.Log.i("SKAMLINK","keys failed: ${it.message}");emptyMap() }
            runCatching { source.modes(peers) }.onSuccess { modes=it;modesRead=true }
            val me=runCatching { source.self() }.getOrNull()
            main.post { if(sides[endpoint]!==side) { keys.values.forEach { it.fill(0) };return@post }
                side.keys=keys;side.peers=peers;side.self=me;android.util.Log.i("SKAMLINK","pair keys: ${keys.size}");prove(endpoint,side);take(endpoint,side);check(endpoint,side) }
        })
        if(!accepted)android.util.Log.i("SKAMLINK","account busy: $endpoint stays unknown")
    }
    /** PROOF once both nonces and the keys are here: one tag a key, in this side's role. The first time, the halves this phone
     * owes go before it (ANSWER), sealed off Main. */
    private fun prove(endpoint:String,side:Side) {
        val theirs=side.theirs ?: return;val keys=side.keys ?: return;val ctx=context ?: return
        val transcript=LinkProof.transcript(side.mine,theirs,side.token);val role=LinkProof.role(side.mine,theirs)
        val tags=keys.values.take(MAX_TAGS).fold(byteArrayOf(PROOF)) { acc,k -> acc+LinkProof.tag(k,role,transcript) }
        val source=LinkHost.source;val peers=side.peers
        if(side.answered || source==null || peers==null) { sendPairs(endpoint,side);LinkChannels.send(ctx,tags,listOf(endpoint));return }
        // Taken as answering until the answers are read: a PROOF that came meanwhile is not a stranger's yet.
        side.answered=true;side.answering=true
        val accepted=source.run(Runnable {
            val answers=runCatching { source.answers(peers,role,transcript) }.getOrElse { android.util.Log.i("SKAMLINK","answers failed: ${it.javaClass.simpleName}");emptyList() }
            main.post {
                if(sides[endpoint]!==side)return@post
                side.answering=answers.isNotEmpty()
                if(answers.isNotEmpty()) {
                    LinkChannels.send(ctx,answers.take(MAX_ANSWERS).fold(byteArrayOf(ANSWER)) { acc,a -> acc+a },listOf(endpoint))
                    android.util.Log.i("SKAMLINK","answers over the link: ${answers.size}")
                }
                sendPairs(endpoint,side)
                LinkChannels.send(ctx,tags,listOf(endpoint))
                if(!side.answering)check(endpoint,side)
            }
        })
        if(!accepted) { side.answering=false;sendPairs(endpoint,side);LinkChannels.send(ctx,tags,listOf(endpoint)) }
    }
    /** The codes shown or scanned in person not sent to [endpoint] yet: this side's account, device and half under each. */
    private fun sendPairs(endpoint:String,side:Side) {
        val theirs=side.theirs ?: return;val me=side.self ?: return;val ctx=context ?: return
        val now=SystemClock.elapsedRealtime()
        pairings.filter { it.until<now }.takeIf { it.isNotEmpty() }?.let { old -> pairings=pairings-old.toSet();old.forEach { it.wipe() } }
        val fresh=pairings.filter { it.until>=now && it !in side.paired }.take(4)
        if(fresh.isEmpty())return
        val transcript=LinkProof.transcript(side.mine,theirs,side.token);val role=LinkProof.role(side.mine,theirs)
        val frame=runCatching { fresh.fold(byteArrayOf(PAIR)) { acc,p -> acc+LinkProof.sealPair(p.secret,role,transcript,me.first,me.second,p.half) } }.getOrNull() ?: return
        side.paired.addAll(fresh)
        if(LinkChannels.send(ctx,frame,listOf(endpoint))>0)android.util.Log.i("SKAMLINK","in-person codes over the link: ${fresh.size}")
    }
    /** The other side's sealed halves, once the nonce is here: one opened under a code this phone holds - from that code's contact
     * only - is kept off Main as a pair; then the keys are read again, this side proves itself with them and checks the other
     * again. The others wait for a code scanned later (and for the one being kept). */
    private fun pairIn(endpoint:String,side:Side) {
        if(side.pairEntries.isEmpty() || side.pairing)return
        val theirs=side.theirs ?: return
        val source=LinkHost.source ?: return
        val transcript=LinkProof.transcript(side.mine,theirs,side.token);val role=3-LinkProof.role(side.mine,theirs)
        val now=SystemClock.elapsedRealtime()
        var found:Pair<Pairing,LinkProof.Paired>?=null
        val spent=ArrayList<ByteArray>()
        for(p in pairings) {
            if(p.until<now)continue
            for(e in side.pairEntries) {
                val o=LinkProof.openPair(p.secret,role,transcript,e) ?: continue
                spent.add(e)
                if(o.account!=p.peer) { o.half.fill(0);android.util.Log.i("SKAMLINK","in-person code from another account: $endpoint");continue }
                found=p to o;break
            }
            if(found!=null)break
        }
        side.pairEntries.removeAll { e -> spent.any { it===e } }
        if(found==null) { android.util.Log.i("SKAMLINK","in-person codes: none for this phone yet");check(endpoint,side);return }
        val (p,o)=found
        side.pairing=true
        val accepted=source.run(Runnable {
            val kept=runCatching { source.keepPair(p.peer,o.device,p.half,o.half);true }.getOrElse { android.util.Log.i("SKAMLINK","in-person pair not kept: ${it.javaClass.simpleName}");false }
            o.half.fill(0)
            val peers=if(kept)runCatching { source.peers() }.getOrDefault(emptyList()) else emptyList()
            val keys=if(kept)runCatching { source.keys(peers) }.getOrDefault(emptyMap()) else emptyMap()
            main.post {
                if(sides[endpoint]!==side) { keys.values.forEach { it.fill(0) };return@post }
                side.pairing=false
                if(kept) {
                    // The code stays until it runs out: the other phone may still need this side's half under it (it is the same
                    // pair again then).
                    android.util.Log.i("SKAMLINK","paired in person: ${p.peer.take(8)}…")
                    side.keys?.values?.forEach { it.fill(0) };side.keys=keys;side.peers=peers
                    prove(endpoint,side)
                    LinkHost.changed()
                }
                pairIn(endpoint,side)
                check(endpoint,side)
            }
        })
        if(!accepted) { side.pairing=false;o.half.fill(0) }
    }
    /** An ANSWER frame, once the nonce and the accounts are here: the halves made for this device's unanswered ones are kept off
     * Main; then the keys are read again, this side proves itself with them and checks the other's PROOF again. */
    private fun take(endpoint:String,side:Side) {
        val frame=side.answerFrame ?: return;val theirs=side.theirs ?: return;val peers=side.peers ?: return
        if(side.taking)return
        val source=LinkHost.source ?: return
        side.taking=true
        val transcript=LinkProof.transcript(side.mine,theirs,side.token);val role=3-LinkProof.role(side.mine,theirs)
        val entries=(0 until (frame.size-1)/LinkProof.ANSWER).map { frame.copyOfRange(1+it*LinkProof.ANSWER,1+(it+1)*LinkProof.ANSWER) }
        val accepted=source.run(Runnable {
            val kept=runCatching { source.takeAnswers(peers,role,transcript,entries) }.getOrElse { android.util.Log.i("SKAMLINK","answers not kept: ${it.javaClass.simpleName}");0 }
            val keys=if(kept>0)runCatching { source.keys(peers) }.getOrDefault(emptyMap()) else emptyMap()
            main.post {
                if(sides[endpoint]!==side) { keys.values.forEach { it.fill(0) };return@post }
                side.taking=false
                if(kept>0) {
                    android.util.Log.i("SKAMLINK","answers kept: $kept")
                    side.keys?.values?.forEach { it.fill(0) };side.keys=keys
                    prove(endpoint,side)
                    LinkHost.changed()
                }
                check(endpoint,side)
            }
        })
        if(!accepted)side.taking=false
    }
    /** The other side among this phone's keys: the key whose tag in the other's role it sent. */
    private fun check(endpoint:String,side:Side) {
        val proof=side.proof ?: return;val theirs=side.theirs ?: return;val keys=side.keys ?: return
        if(side.who!=null)return
        val transcript=LinkProof.transcript(side.mine,theirs,side.token);val other=3-LinkProof.role(side.mine,theirs)
        val sent=(0 until proof.size/LinkProof.TAG).map { proof.copyOfRange(it*LinkProof.TAG,(it+1)*LinkProof.TAG) }
        val match=keys.entries.firstOrNull { (_,k) -> val t=LinkProof.tag(k,other,transcript);sent.any { java.security.MessageDigest.isEqual(it,t) } }?.key
        if(match!=null) {
            side.who=match;android.util.Log.i("SKAMLINK","identified $endpoint as ${match.first.take(8)}… device ${match.second.take(6)}…")
            // The same device met before under another endpoint (it started again): that one is gone, not asked any more.
            synchronized(met) { met.entries.filter { it.value==match && it.key!=endpoint }.map { it.key }.also { old -> old.forEach { met.remove(it) } }
                .also { met[endpoint]=match;if(met.size>64)met.keys.firstOrNull()?.let { met.remove(it) } } }
                .forEach { old -> context?.let { LinkChannels.stale(it,old) } }
            if(modes[match.first]==BLUETOOTH && LinkChannels.isNearby(endpoint) && LinkChannels.quality(endpoint)>=3 && context?.let { NearbyLink.lowPowerAgain(it,endpoint) }==true)return
            if(modes[match.first]==WIFI)wifiCheck(endpoint)
            publish()
            listener?.identified(endpoint,match.first,match.second)
            // What was written to that contact while it was away goes now; what this phone carries, too (stage 3а).
            // Without a line to the server, the queued messages for contacts not met go with it too (the gateway).
            LinkHost.source?.let { s -> s.run(Runnable { runCatching { s.flush(match.first) }
                if(runCatching { s.online() }.getOrDefault(true)==false)runCatching { s.relayPending() } }) }
            carry()
            // What each side takes from the other, told by the phone that decides it (step 2).
            side.permits?.let { side.permits=null;keepPermits(match.first,it) }
            sendPermits(endpoint,match.first)
        } else if(side.taking || side.pairing || side.answerFrame!=null && side.peers==null || (side.answering || pairingActive()) && side.proofs<3) {
            // A pair being made over this connection: the other phone proves itself again with the new key (or is dropped when
            // PROVE_MS passes).
            android.util.Log.i("SKAMLINK","not known yet: $endpoint (${sent.size} tags), a pair being made")
        } else {
            android.util.Log.i("SKAMLINK","nobody known: $endpoint (${sent.size} tags)")
            listener?.refused(endpoint)
            drop(endpoint)
        }
    }
    /** This phone tells [endpoint] - [account]'s identified device -
     * what this account takes from it, from its own kept choice (nothing when none is kept). Main. */
    private fun sendPermits(endpoint:String,account:String) {
        val source=LinkHost.source ?: return
        source.run(Runnable {
            val bits=runCatching { source.permitsFor(account) }.getOrNull() ?: return@Runnable
            main.post { val ctx=context ?: return@post
                if(sides[endpoint]?.who?.first==account && LinkChannels.send(ctx,byteArrayOf(PERMITS,bits.toByte()),listOf(endpoint))>0)
                    android.util.Log.i("SKAMLINK","permits told: $bits") }
        })
    }
    /** [account]'s phone said what it takes from this account: kept off Main. */
    private fun keepPermits(account:String,bits:Int) {
        val source=LinkHost.source ?: return
        source.run(Runnable { runCatching { source.keepPermits(account,bits) }.onSuccess { android.util.Log.i("SKAMLINK","permits kept: $bits") } })
    }
    /** This account's choice or block list changed: every identified device is told again. Any thread. */
    fun republishPermits() { main.post { sides.entries.forEach { (endpoint,side) -> side.who?.let { sendPermits(endpoint,it.first) } } } }
    /** A phone that has not proved itself by [PROVE_MS] is dropped - later while a code shown or scanned in person is looked for. */
    private fun deadline(endpoint:String,side:Side) {
        main.postDelayed({
            if(sides[endpoint]!==side || side.who!=null)return@postDelayed
            if(pairingActive()) { deadline(endpoint,side);return@postDelayed }
            android.util.Log.i("SKAMLINK","no proof in time: $endpoint");drop(endpoint)
        },PROVE_MS)
    }
    /** A stranger, or a phone that never proved itself: disconnected and not met again this run. */
    private fun drop(endpoint:String) { sides.remove(endpoint)?.wipe();context?.let { LinkChannels.disconnect(it,endpoint,shun=true) } }
}
