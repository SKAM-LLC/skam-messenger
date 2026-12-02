package com.skammessenger.link

import android.content.Context
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Links without the internet, stage 3а: a chat envelope for a contact not met nearby goes to the contacts that are - each carries it
 * on to the contacts it meets, at most [MAX_HOPS] times, for at most [TTL_MS]. Inside is the same envelope signed for the
 * receiving device (only it opens it); outside, a route tag only that device recognises: HMAC of the pair key it shares with
 * the sending device (version 2: a fresh salt and its MAC each time - a carrier never sees who it is for). Text only, at most
 * [MAX_BYTES]; a carrier keeps at most [STORE_COUNT] packets and [STORE_BYTES], takes at most [PER_NEIGHBOUR_HOUR] an hour
 * from one contact. Carrying for others is the person's choice ([enabled], off until turned on); what comes for this phone
 * itself is always taken. No Android here but the switch: the store and the packet are tested on the JVM.
 * Version 2: version 1 carried the server's envelope as it is, whose open header
 * names both accounts - a carrier saw who writes to whom. Now the envelope is sealed for the receiving device ([seal]: AES-GCM
 * under a key from the pair key, bound to the tag and the expiry), and beside it, optionally, a box sealed for the server's
 * gateway key ([gatePlain], sealed by the app): a carrier with the internet hands that box to the server, which opens it and
 * admits the envelope as if its sender had sent it. A carrier sees a tag that is new for every packet and two opaque boxes,
 * both padded to whole blocks ([PAD]) - not who writes, to whom, or how much (security review 2026-11-27: one tag an hour
 * showed a carrier which packets belonged to one pair, and the exact sizes their length).
 */
internal object LinkRelay {
    const val TAG=16
    const val MAX_HOPS=3
    const val TTL_MS=24*3_600_000L
    const val MAX_BYTES=16*1024
    const val STORE_BYTES=2*1024*1024
    const val STORE_COUNT=500
    const val PER_NEIGHBOUR_HOUR=50
    private const val VERSION:Byte=2
    private const val PREFS="skam_link_relay"
    private const val KEY="carry"

    /** «Передавать письма знакомых рядом» (this phone, every account on it). */
    fun enabled(context:Context):Boolean = context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(KEY,false)
    fun setEnabled(context:Context,on:Boolean) { context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(KEY,on).apply() }

    fun hour(nowMs:Long)=Math.floorDiv(nowMs,3_600_000L)
    /** A route tag of the pair key [pairKey], new each time: 8 random bytes and the pair key's MAC of them (never one of
     * LinkProof's: its own label). Only the device sharing that key recognises it ([matches]); two tags of one pair look
     * unrelated. */
    fun tag(pairKey:ByteArray):ByteArray { val salt=ByteArray(SALT).also(random::nextBytes);return salt+tagMac(pairKey,salt) }
    fun matches(pairKey:ByteArray,tag:ByteArray):Boolean =
        tag.size==TAG && java.security.MessageDigest.isEqual(tagMac(pairKey,tag.copyOf(SALT)),tag.copyOfRange(SALT,TAG))
    private const val SALT=8
    private fun tagMac(pairKey:ByteArray,salt:ByteArray):ByteArray {
        val mac=Mac.getInstance("HmacSHA256");mac.init(SecretKeySpec(pairKey,"HmacSHA256"))
        mac.update("skam-relay-v2".toByteArray(Charsets.US_ASCII));mac.update(salt)
        return mac.doFinal().copyOf(TAG-SALT)
    }
    /** [hops]: how many times more it may be carried on after this receipt. [body]: the envelope sealed for the receiving device
     * ([seal]); [gate]: the same sealed for the server's gateway, or null. */
    class Packet(val tag:ByteArray,val hops:Int,val expiresAt:Long,val body:ByteArray,val gate:ByteArray?) {
        /** The same message whatever way it came (a different count of hops is still the same message). */
        val id:String by lazy { java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) } }
        val size get()=TAG+body.size+(gate?.size ?: 0)
        /** Its [encode]d length: the frame carries one byte more (the link's kind). */
        val wireSize get()=30+body.size+(gate?.size ?: 0)
        fun next()=Packet(tag,hops-1,expiresAt,body,gate)
        fun withoutGate()=Packet(tag,hops,expiresAt,body,null)
    }
    /** Both boxes' contents are padded to whole blocks of this. */
    const val PAD=512
    private fun padded(n:Int)=(n+PAD-1)/PAD*PAD
    /** The sealed envelope for the receiving device: nonce (12) + AES-GCM (16) of the padded content; at most this long. */
    const val BODY_MAX=12+16+(1+255+2+MAX_BYTES+PAD-1)/PAD*PAD
    /** A whole packet on the link: one frame of NearbyLink (32 KB) less its kind byte (review 2026-11-27: a larger one made
     * the carrier's link throw when it passed it on). */
    const val FRAME_MAX=32*1024-1
    /** The box for the server: crypto_box_seal (48 more) of [gatePlain]; it and the body fit one frame. */
    const val GATE_MAX=FRAME_MAX-30
    /** A contact whose boxes the server refused this many times in an hour: its packets are carried on, not handed over. */
    const val REFUSED_HOUR=5
    /** Clocks of two phones differ: a packet dated this much ahead is still taken. */
    const val SKEW_MS=15*60_000L
    private val random=java.security.SecureRandom()
    private fun bodyKey(pairKey:ByteArray):ByteArray {
        val mac=Mac.getInstance("HmacSHA256");mac.init(SecretKeySpec(pairKey,"HmacSHA256"))
        return mac.doFinal("skam-relay-body-v2".toByteArray(Charsets.US_ASCII))
    }
    private fun aad(tag:ByteArray,expiresAt:Long)=tag+ByteArray(8) { (expiresAt ushr (56-8*it)).toByte() }
    /** [envelope] and its [sig] sealed for the device that shares [pairKey] with this one; null when they do not fit. */
    fun seal(pairKey:ByteArray,tag:ByteArray,expiresAt:Long,sig:String,envelope:String):ByteArray? {
        val s=sig.toByteArray(Charsets.US_ASCII);val e=envelope.toByteArray(Charsets.UTF_8)
        if(s.size !in 1..255 || e.isEmpty() || e.size>MAX_BYTES || !sig.all { it in '!'..'~' })return null
        // sig length (1) | sig | envelope length (2) | envelope | zeros to a whole block.
        val plain=(byteArrayOf(s.size.toByte())+s+byteArrayOf((e.size ushr 8).toByte(),e.size.toByte())+e).let { it.copyOf(padded(it.size)) }
        val key=bodyKey(pairKey);val nonce=ByteArray(12).also(random::nextBytes)
        return try {
            val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.ENCRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce))
            c.updateAAD(aad(tag,expiresAt));nonce+c.doFinal(plain)
        } finally { key.fill(0);plain.fill(0) }
    }
    /** For a contact this phone shares no pair key with (phones 2026-11-27: the gateway for every contact, not only «Авто»): a
     * tag and a body of random bytes, as long as [seal] would make them - a carrier tells them from a sealed one by nothing, no
     * device recognises the tag, and only the box for the server beside them reaches that contact. Null when they do not fit. */
    fun blind(sig:String,envelope:String):Pair<ByteArray,ByteArray>? {
        val s=sig.toByteArray(Charsets.US_ASCII).size;val e=envelope.toByteArray(Charsets.UTF_8).size
        if(s !in 1..255 || e==0 || e>MAX_BYTES || !sig.all { it in '!'..'~' })return null
        return ByteArray(TAG).also(random::nextBytes) to ByteArray(12+padded(1+s+2+e)+16).also(random::nextBytes)
    }
    /** The signature and envelope of a [body] sealed for this device by its pair key; null when it is not, or is altered. */
    fun open(pairKey:ByteArray,tag:ByteArray,expiresAt:Long,body:ByteArray):Pair<String,String>? {
        if(body.size !in 12+16+2..BODY_MAX)return null
        val key=bodyKey(pairKey)
        val plain=try {
            val c=Cipher.getInstance("AES/GCM/NoPadding");c.init(Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,body,0,12))
            c.updateAAD(aad(tag,expiresAt));c.doFinal(body,12,body.size-12)
        } catch(_:Exception) { return null } finally { key.fill(0) }
        try {
            val n=plain[0].toInt() and 0xff
            if(n==0 || plain.size<1+n+2)return null
            val m=((plain[1+n].toInt() and 0xff) shl 8) or (plain[2+n].toInt() and 0xff)
            if(m<1 || plain.size<3+n+m || (3+n+m until plain.size).any { plain[it].toInt()!=0 })return null
            val sig=String(plain,1,n,Charsets.US_ASCII);if(!sig.all { it in '!'..'~' })return null
            return sig to String(plain,3+n,m,Charsets.UTF_8)
        } finally { plain.fill(0) }
    }
    /** What the server's box holds (UTF-8 JSON, spaces after it to a whole block): the envelope, its signature and the hour it
     * was made (only the hour: the server needs no more to refuse an old one). */
    fun gatePlain(sig:String,envelope:String,madeAt:Long):ByteArray {
        val json=org.json.JSONObject().put("v",1).put("sig",sig).put("envelope",envelope).put("at",hour(madeAt)*3_600_000L)
            .toString().toByteArray(Charsets.UTF_8)
        return json.copyOf(padded(json.size)).also { it.fill(' '.code.toByte(),json.size,it.size) }
    }

    /** version (2) | tag (16) | hops (1) | expiresAt (8, ms) | body length (2) | body | gate length (2) | gate. */
    fun encode(p:Packet):ByteArray? {
        if(p.tag.size!=TAG || p.hops !in 0..MAX_HOPS || p.body.size !in 12+16+PAD..BODY_MAX || (p.gate!=null && p.gate.size !in 49..GATE_MAX) ||
            p.wireSize>FRAME_MAX)return null
        val out=java.io.ByteArrayOutputStream()
        out.write(VERSION.toInt());out.write(p.tag);out.write(p.hops)
        for(i in 0 until 8)out.write((p.expiresAt ushr (56-8*i)).toInt() and 0xff)
        out.write(p.body.size ushr 8);out.write(p.body.size and 0xff);out.write(p.body)
        val g=p.gate ?: byteArrayOf()
        out.write(g.size ushr 8);out.write(g.size and 0xff);out.write(g)
        return out.toByteArray()
    }
    fun decode(b:ByteArray,from:Int=0):Packet? {
        val head=1+TAG+1+8
        if(b.size-from<head+2 || b.size-from>FRAME_MAX || b[from]!=VERSION)return null
        val tag=b.copyOfRange(from+1,from+1+TAG);val hops=b[from+1+TAG].toInt() and 0xff
        var at=0L;for(i in 0 until 8)at=(at shl 8) or (b[from+2+TAG+i].toLong() and 0xff)
        var i=from+head
        val bn=((b[i].toInt() and 0xff) shl 8) or (b[i+1].toInt() and 0xff);i+=2
        if(hops>MAX_HOPS || bn !in 12+16+PAD..BODY_MAX || b.size-i<bn+2)return null
        val body=b.copyOfRange(i,i+bn);i+=bn
        val gn=((b[i].toInt() and 0xff) shl 8) or (b[i+1].toInt() and 0xff);i+=2
        if(b.size-i!=gn || (gn!=0 && gn !in 49..GATE_MAX))return null
        return Packet(tag,hops,at,body,if(gn==0)null else b.copyOfRange(i,i+gn))
    }

    /** What this phone carries for others (and its own packets for contacts not met): in memory only, gone with the link. */
    class Store(private val clock:()->Long=System::currentTimeMillis) {
        private class Kept(var packet:Packet,var size:Int,val from:String?,val sentTo:MutableSet<String> = HashSet()) { var gated=false }
        private val kept=LinkedHashMap<String,Kept>()
        private val seen=LinkedHashSet<String>()
        private val counts=HashMap<String,Pair<Long,Int>>()
        private var bytes=0
        @Synchronized fun seen(id:String)=id in seen
        @Synchronized fun markSeen(id:String) { seen.add(id);while(seen.size>4*STORE_COUNT)seen.remove(seen.first()) }
        /** [p] from contact [neighbour] (null: this phone's own) kept to be carried on; false when refused - met before,
         * out of time or hops, too big, or over the contact's hourly share. The oldest go when the store is full. */
        @Synchronized fun accept(p:Packet,neighbour:String?):Boolean {
            val now=clock()
            drop(now)
            if(p.id in seen || p.hops<0 || p.expiresAt<=now || p.expiresAt>now+TTL_MS+SKEW_MS)return false
            val size=p.size
            if(p.body.size>BODY_MAX || (p.gate?.size ?: 0)>GATE_MAX || p.wireSize>FRAME_MAX)return false
            if(neighbour!=null) {
                val h=hour(now);val c=counts[neighbour]?.takeIf { it.first==h }?.second ?: 0
                if(c>=PER_NEIGHBOUR_HOUR)return false
                counts[neighbour]=h to c+1
                if(counts.size>256)counts.keys.firstOrNull()?.let { counts.remove(it) }
            }
            markSeen(p.id)
            kept[p.id]=Kept(p,size,neighbour);bytes+=size
            while(kept.size>STORE_COUNT || bytes>STORE_BYTES) { val first=kept.keys.first();bytes-=kept.remove(first)!!.size }
            return true
        }
        /** The packets [neighbour] has not had - not from it, not sent to it yet - each marked sent to it now. */
        @Synchronized fun due(neighbour:String):List<Packet> {
            drop(clock())
            return kept.values.filter { it.from!=neighbour && neighbour !in it.sentTo }.onEach { it.sentTo.add(neighbour) }.map { it.packet }
        }
        @Synchronized fun count()=kept.size
        /** The gateway: the kept packets with a box for the server not handed to it yet, each marked handed. */
        @Synchronized fun forGateway():List<Packet> { val now=clock();drop(now)
            val h=hour(now);refused.entries.removeIf { it.value.first!=h }
            return kept.values.filter { it.packet.gate!=null && !it.gated && (refused[it.from]?.second ?: 0)<REFUSED_HOUR }
                .onEach { it.gated=true }.map { it.packet } }
        /** Contact to (hour, boxes refused in it) (review 2026-11-27: anyone can make a box, so junk ones from one contact
         * stop costing this phone's share at the server). */
        private val refused=HashMap<String?,Pair<Long,Int>>()
        /** The server took the box (or had it already): nothing more to carry. */
        @Synchronized fun delivered(id:String) { kept.remove(id)?.let { bytes-=it.size } }
        /** The hand-over did not happen (no line now): the box is offered again later. */
        @Synchronized fun gatewayLater(id:String) { kept[id]?.gated=false }
        /** The server refused the box (review 2026-11-27): the box goes, the envelope for its device is carried on as before. */
        @Synchronized fun dropGate(id:String) { val k=kept[id] ?: return
            k.packet=k.packet.withoutGate();bytes-=k.size;k.size=k.packet.size;bytes+=k.size
            val h=hour(clock());val r=refused[k.from]?.takeIf { it.first==h }?.second ?: 0;refused[k.from]=h to r+1
            if(refused.size>256)refused.keys.firstOrNull()?.let { refused.remove(it) } }
        /** Whether [id] is kept now (not carried on yet, or still due to someone). */
        @Synchronized fun keeps(id:String)=id in kept
        @Synchronized fun clear() { kept.clear();counts.clear();seen.clear();refused.clear();bytes=0 }
        private fun drop(now:Long) { val it=kept.values.iterator();while(it.hasNext()) { val k=it.next();if(k.packet.expiresAt<=now) { bytes-=k.size;it.remove() } } }
    }
}
