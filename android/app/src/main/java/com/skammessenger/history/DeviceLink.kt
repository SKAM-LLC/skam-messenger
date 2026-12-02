package com.skammessenger.history

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One link session
 * between a NEW phone, which shows the QR, and an OLD one, which scans it after its PIN or screen lock and shows the
 * confirmation code only in its «S.K.A.M — system» chat. The server's mailbox (server/device-link.js) carries the slots:
 *  - hello old → new: the old phone's one-time X25519 key;
 *  - proofN new → old: a MAC of the code typed on the new phone (N = 1..[ATTEMPTS]);
 *  - answerN old → new: that code was right or wrong (MACed);
 *  - seal old → new: the account's 32-byte seed (the 24 words' value) and its name, sealed for this session only;
 *  - end either: the session is over (refused or cancelled).
 * The QR carries the new phone's key past the server (the camera), so only the new phone can open the seal; the code never
 * leaves the old phone but in its own chat, so a QR someone else shows gets nothing without it. A server that swaps the
 * hello can learn the code from a proof, yet can neither open the seal nor prove the code to the old phone. Pure: the X25519
 * and the AEAD come from [Crypto] (sodium on the phone, the JDK in the tests); the keys and MACs are HMAC-SHA256. */
internal object DeviceLink {
    const val VERSION="skam-link:1"
    const val TTL_MS=5*60_000L
    /** A code sent in its five minutes is still answered for this long after them (emulators 2026-11-11: typed seconds before
     * the end, the old phone - whose five minutes begin later, at its scan - took it and sent the account, but the new phone
     * had already ended the session; the old one said «Новый телефон подключён» and the new one «Время вышло»). */
    const val GRACE_MS=60_000L
    const val ATTEMPTS=3
    const val POLL_MS=1_500L
    private val SID=Regex("^[A-Za-z0-9_-]{22}$")
    private val KEY=Regex("^[A-Za-z0-9_-]{43}$")
    private val DATA=Regex("^[A-Za-z0-9_-]{1,1024}$")

    interface Crypto {
        fun random(n:Int):ByteArray
        /** A one-time X25519 key pair: public, secret. */
        fun keypair():Pair<ByteArray,ByteArray>
        /** X25519 of [secret] and [public] (32 bytes); null for a key that gives no secret (a low-order point). */
        fun shared(secret:ByteArray,public:ByteArray):ByteArray?
        val nonceBytes:Int
        fun seal(key:ByteArray,nonce:ByteArray,plain:ByteArray,aad:ByteArray):ByteArray
        fun open(key:ByteArray,nonce:ByteArray,packed:ByteArray,aad:ByteArray):ByteArray?
    }
    /** The session's slots on the server: [get] null while a slot is not written yet; [put] false when it was already. */
    interface Mailbox {
        fun get(sid:String,slot:String):String?
        fun put(sid:String,slot:String,data:String):Boolean
    }

    class Offer(val sid:String,val key:ByteArray)
    fun qr(sid:String,key:ByteArray)="$VERSION:$sid:${b64(key)}"
    /** The new phone's QR read by the old one; null for anything else (another app's code, a link, a damaged read). */
    fun parse(text:String):Offer? {
        val parts=text.trim().split(':')
        if(parts.size!=4 || "${parts[0]}:${parts[1]}"!=VERSION || !SID.matches(parts[2]) || !KEY.matches(parts[3]))return null
        val key=unb64(parts[3])?.takeIf { it.size==32 } ?: return null
        return Offer(parts[2],key)
    }

    class Keys(val proof:ByteArray,val seal:ByteArray):AutoCloseable { override fun close() { proof.fill(0);seal.fill(0) } }
    fun keys(shared:ByteArray,sid:String,newKey:ByteArray,oldKey:ByteArray):Keys {
        val context=("$VERSION keys:$sid:").toByteArray(Charsets.US_ASCII)+newKey+oldKey
        val prk=hmac(shared,context)
        try { return Keys(hmac(prk,"proof".toByteArray()),hmac(prk,"seal".toByteArray())) } finally { prk.fill(0) }
    }
    /** Six digits, every value as likely (a 32-bit draw below the largest multiple of a million). */
    fun code(c:Crypto):String {
        val bound=(1L shl 32)-((1L shl 32)%1_000_000L)
        while(true) {
            val r=c.random(4)
            val v=((r[0].toLong() and 0xff) shl 24) or ((r[1].toLong() and 0xff) shl 16) or ((r[2].toLong() and 0xff) shl 8) or (r[3].toLong() and 0xff)
            r.fill(0)
            // Never String.format: a phone in Arabic or Persian would write other digits (review 2026-11-03).
            if(v<bound)return (v%1_000_000L).toString().padStart(6,'0')
        }
    }
    fun proof(k:Keys,attempt:Int,code:String)=hmac(k.proof,"$VERSION proof $attempt:$code".toByteArray(Charsets.US_ASCII))
    fun answer(k:Keys,attempt:Int,right:Boolean)=hmac(k.proof,"$VERSION answer $attempt:${if(right)"right" else "wrong"}".toByteArray(Charsets.US_ASCII))
    /** The account's name goes with the seed: the new phone restores it as the phrase would, without asking for one. */
    const val MAX_NAME=40
    /** A 12-word account moves as its phrase - 16 bytes of
     * entropy - sealed under a label of its own, so the new phone keeps the words and makes the key from them; an older
     * account moves as its 32-byte seed under v1's. A phone too old for the 12 words cannot open that seal and makes nothing
     * (fails closed): never an account without its words. The QR stays v1's. */
    private const val PHRASE_SEAL="skam-link:2"
    fun sealSeed(c:Crypto,k:Keys,sid:String,seed:ByteArray,name:String):ByteArray {
        require(seed.size==32 || seed.size==16)
        val label=if(seed.size==16)PHRASE_SEAL else VERSION
        val plain=seed+name.trim().take(MAX_NAME).toByteArray(Charsets.UTF_8)
        try {
            val nonce=c.random(c.nonceBytes)
            return nonce+c.seal(k.seal,nonce,plain,"$label seal:$sid".toByteArray(Charsets.US_ASCII))
        } finally { plain.fill(0) }
    }
    /** [seed]: an older account's 32-byte seed, or a 12-word account's 16 bytes of entropy ([twelve]). */
    class Sealed(val seed:ByteArray,val name:String) { val twelve get()=seed.size==16 }
    fun openSeed(c:Crypto,k:Keys,sid:String,data:ByteArray):Sealed? {
        if(data.size<=c.nonceBytes)return null
        val nonce=data.copyOfRange(0,c.nonceBytes);val box=data.copyOfRange(c.nonceBytes,data.size)
        for((label,size) in listOf(VERSION to 32,PHRASE_SEAL to 16)) {
            val plain=c.open(k.seal,nonce,box,"$label seal:$sid".toByteArray(Charsets.US_ASCII)) ?: continue
            try {
                if(plain.size<size || plain.size>size+MAX_NAME*4)return null
                val name=String(plain,size,plain.size-size,Charsets.UTF_8).trim().take(MAX_NAME).filter { it>=' ' && it!='\u007f' }
                return Sealed(plain.copyOfRange(0,size),name)
            } finally { plain.fill(0) }
        }
        return null
    }

    /** Where the old phone left this
     * account's recent texts - an upload sealed by a one-time key of its own; the reference (its id and that key) is sealed for
     * this session as the seed is, in a slot of its own («hist»), written just before the seal. Optional: without it the
     * account comes alone. */
    const val MAX_HISTORY_REF=600
    fun sealHistory(c:Crypto,k:Keys,sid:String,ref:String):ByteArray {
        val plain=ref.toByteArray(Charsets.UTF_8);require(plain.size in 1..MAX_HISTORY_REF)
        val nonce=c.random(c.nonceBytes)
        return nonce+c.seal(k.seal,nonce,plain,"$VERSION hist:$sid".toByteArray(Charsets.US_ASCII))
    }
    fun openHistory(c:Crypto,k:Keys,sid:String,data:ByteArray):String? {
        if(data.size<=c.nonceBytes)return null
        val plain=c.open(k.seal,data.copyOfRange(0,c.nonceBytes),data.copyOfRange(c.nonceBytes,data.size),"$VERSION hist:$sid".toByteArray(Charsets.US_ASCII)) ?: return null
        return if(plain.size in 1..MAX_HISTORY_REF)String(plain,Charsets.UTF_8) else null
    }

    enum class Stage { WAITING, CODE, CHECKING, RECEIVING, DONE, WRONG_LAST, CANCELLED, EXPIRED, FAILED }
    /** [data] written to [slot]; our own already there counts (a retry after a reply lost on the way), another's does not. */
    private fun putOnce(box:Mailbox,sid:String,slot:String,data:String):Boolean = box.put(sid,slot,data) || box.get(sid,slot)==data

    /** The new phone's side. [poll] every [POLL_MS] off the main thread; [submit] the typed code in [Stage.CODE]. */
    class NewPhone(private val c:Crypto,private val box:Mailbox,private val now:()->Long):AutoCloseable {
        val sid:String=b64(c.random(16))
        private val pair=c.keypair()
        private val started=now()
        val qr:String=qr(sid,pair.first)
        @Volatile var stage=Stage.WAITING;private set
        /** Tries left for the code (shown after a wrong one). */
        @Volatile var left=ATTEMPTS;private set
        private var keys:Keys?=null
        private var attempt=0
        private var seed:ByteArray?=null
        private var polls=0
        /** The account's name from the old phone, once [Stage.DONE]. */
        @Volatile var name:String="";private set
        @Synchronized fun poll():Stage {
            if(stage in FINAL)return stage
            val age=now()-started
            if(age>TTL_MS && (stage!=Stage.CHECKING && stage!=Stage.RECEIVING || age>TTL_MS+GRACE_MS)) { finish(Stage.EXPIRED);return stage }
            polls++
            // The answer first: the old phone ends the session after a last wrong code, and that is «wrong», not «cancelled».
            if(stage==Stage.CHECKING) box.get(sid,"answer$attempt")?.let { raw ->
                val k=keys ?: return fail()
                val got=unb64(raw) ?: return fail()
                when {
                    MessageDigest.isEqual(got,answer(k,attempt,true)) -> stage=Stage.RECEIVING
                    MessageDigest.isEqual(got,answer(k,attempt,false)) -> { left=ATTEMPTS-attempt;if(left<=0) { finish(Stage.WRONG_LAST);return stage } else stage=Stage.CODE }
                    else -> return fail()
                }
            }
            // «end» every other turn: the mailbox counts each read (two phones behind one address share its budget).
            if(polls%2==1 && box.get(sid,"end")!=null) { finish(Stage.CANCELLED);return stage }
            when(stage) {
                Stage.WAITING -> box.get(sid,"hello")?.let { hello ->
                    val old=unb64(hello)?.takeIf { it.size==32 } ?: return fail()
                    val shared=c.shared(pair.second,old) ?: return fail()
                    try { keys=keys(shared,sid,pair.first,old) } finally { shared.fill(0) }
                    stage=Stage.CODE
                }
                Stage.RECEIVING -> box.get(sid,"seal")?.let { raw ->
                    val k=keys ?: return fail()
                    val opened=openSeed(c,k,sid,unb64(raw) ?: return fail()) ?: return fail()
                    // The history's reference, written before the seal; a missing or unreadable one is only no history.
                    history=runCatching { box.get(sid,"hist")?.let { h -> unb64(h)?.let { openHistory(c,k,sid,it) } } }.getOrNull()
                    seed=opened.seed;name=opened.name;finish(Stage.DONE)
                }
                else -> {}
            }
            return stage
        }
        /** The six digits typed: false when not now (the code is not asked) or not six digits. */
        @Synchronized fun submit(code:String):Boolean {
            val k=keys
            if(stage!=Stage.CODE || k==null || !Regex("^[0-9]{6}$").matches(code) || attempt>=ATTEMPTS || now()-started>TTL_MS)return false
            attempt++
            // A lost connection is not a try: the same attempt is written again on the next submit.
            val sent=try { putOnce(box,sid,"proof$attempt",b64(proof(k,attempt,code))) } catch(e:Exception) { attempt--;throw e }
            if(!sent) { fail();return false }
            stage=Stage.CHECKING
            return true
        }
        /** The received seed once (the caller owns and wipes it). */
        @Synchronized fun takeSeed():ByteArray? { val s=seed;seed=null;return s }
        private var history:String?=null
        /** Where the old phone left the recent texts, once [Stage.DONE] (null: none came). Once. */
        @Synchronized fun takeHistory():String? { val h=history;history=null;return h }
        /** Ends the session on the server too (a cancel on this phone), unless it is over already. */
        @Synchronized fun cancel() { if(stage !in FINAL) { runCatching { box.put(sid,"end","cancelled") };finish(Stage.CANCELLED) } }
        /** The other phone hears it too (it would wait out its 5 minutes otherwise). */
        private fun fail():Stage { runCatching { box.put(sid,"end","failed") };finish(Stage.FAILED);return stage }
        private fun finish(end:Stage) { stage=end;keys?.close();keys=null;pair.second.fill(0) }
        @Synchronized override fun close() { if(stage !in FINAL)finish(Stage.CANCELLED);seed?.fill(0);seed=null }
    }

    /** The old phone's side, after its PIN or screen lock gave [seed] (owned here, wiped at the end): [start] writes the
     * hello and answers the code for its own chat; then [poll] every [POLL_MS] off the main thread. */
    class OldPhone(private val c:Crypto,private val box:Mailbox,private val offer:Offer,seed:ByteArray,private val name:String,private val now:()->Long,
                   /** Off Main, once, after the right code and before the seal: the recent texts uploaded, their reference (null: none). */
                   private val history:(()->String?)?=null):AutoCloseable {
        private var historyData:String?=null
        private var seed:ByteArray?=seed.also { require(it.size==32 || it.size==16) }
        private val started=now()
        @Volatile var stage=Stage.WAITING;private set
        private var keys:Keys?=null
        private var code:String?=null
        private var attempt=1
        /** The answer to [attempt] is on the server ([right] its verdict); the seal, once made, is written as made. */
        private var answered=false
        private var right=false
        private var sealData:String?=null
        private var polls=0
        @Synchronized fun start():String? {
            if(stage!=Stage.WAITING || keys!=null)return null
            val pair=c.keypair()
            try {
                val shared=c.shared(pair.second,offer.key) ?: run { fail();return null }
                try { keys=keys(shared,offer.sid,offer.key,pair.first) } finally { shared.fill(0) }
            } finally { pair.second.fill(0) }
            // A session id already used (a second scan of the same QR, or someone else's write): never this phone's.
            if(!box.put(offer.sid,"hello",b64(pair.first))) { fail();return null }
            return code(c).also { code=it }
        }
        /** A request that fails (no network) throws and leaves every step where it was: the next turn goes on from it. */
        @Synchronized fun poll():Stage {
            if(stage in FINAL)return stage
            val k=keys ?: return stage
            if(now()-started>TTL_MS) { finish(Stage.EXPIRED);return stage }
            if(!answered && ++polls%2==1 && box.get(offer.sid,"end")!=null) { finish(Stage.CANCELLED);return stage }
            if(!answered) {
                val raw=box.get(offer.sid,"proof$attempt") ?: return stage
                val verdict=unb64(raw)?.let { MessageDigest.isEqual(it,proof(k,attempt,code ?: return fail())) } ?: false
                if(!putOnce(box,offer.sid,"answer$attempt",b64(answer(k,attempt,verdict))))return fail()
                answered=true;right=verdict
            }
            if(right) {
                // The texts first (never a reason to fail the account's own transfer).
                if(historyData==null)historyData=runCatching { history?.invoke() }.getOrNull()
                    ?.takeIf { it.toByteArray(Charsets.UTF_8).size in 1..MAX_HISTORY_REF }?.let { b64(sealHistory(c,k,offer.sid,it)) } ?: ""
                historyData?.takeIf { it.isNotEmpty() }?.let { h -> runCatching { putOnce(box,offer.sid,"hist",h) } }
                val data=sealData ?: b64(sealSeed(c,k,offer.sid,seed ?: return fail(),name)).also { sealData=it }
                if(!putOnce(box,offer.sid,"seal",data))return fail()
                finish(Stage.DONE)
            } else if(attempt>=ATTEMPTS) { runCatching { box.put(offer.sid,"end","refused") };finish(Stage.WRONG_LAST) }
            else { attempt++;answered=false }
            return stage
        }
        @Synchronized fun cancel() { if(stage !in FINAL) { runCatching { box.put(offer.sid,"end","cancelled") };finish(Stage.CANCELLED) } }
        private fun fail():Stage { runCatching { box.put(offer.sid,"end","failed") };finish(Stage.FAILED);return stage }
        private fun finish(end:Stage) { stage=end;keys?.close();keys=null;seed?.fill(0);seed=null;code=null;sealData=null }
        @Synchronized override fun close() { if(stage !in FINAL)finish(Stage.CANCELLED) }
    }

    private val FINAL=setOf(Stage.DONE,Stage.WRONG_LAST,Stage.CANCELLED,Stage.EXPIRED,Stage.FAILED)
    fun isFinal(stage:Stage)=stage in FINAL
    fun validData(data:String)=DATA.matches(data)
    fun validSid(sid:String)=SID.matches(sid)
    private fun hmac(key:ByteArray,message:ByteArray):ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key,"HmacSHA256"));doFinal(message) }
    fun b64(bytes:ByteArray):String=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64(text:String):ByteArray?=runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()
}
