package com.skammessenger.history

import com.skammessenger.ratchet.*

/** One account's profile card: the photo its phone uploaded sealed (or none), its signed gift profile (or none) and when it was
 * set (a newer card replaces an older one). */
internal data class ProfileCard(val photo:GroupPhoto?,val issued:String,val gift:GiftProfile?=null,val frame:String?=null)
/** What this phone told one device: the card (its issued time), when it last did, and how often (at most twice); [variant]
 * which parts it carried. */
internal data class ProfileTold(val issued:String,val at:Long,val times:Int,val variant:Int=FULL) {
    companion object { const val PHOTO=1;const val GIFT=2;const val FULL=3 }
}
/** Who gets this account's photo from this
 * phone - the added contacts ([CONTACTS], the default), them and everyone with a chat ([ALL]), or those but [except]. */
internal data class PhotoAudience(val mode:Int,val except:List<String> = emptyList()) {
    companion object { const val CONTACTS=0;const val ALL=1;const val EXCEPT=2;const val MAX_EXCEPT=2000 }
}

/** v2 profile photos: this account's own card and
 * when all of its contacts were last looked at for it, what this phone told each device (of a contact, or another device of this
 * account) and when, each contact's newest card and the decrypted photo kept for an account. In the same FULL transaction as the
 * rest of the account's native state; an anchor change isolates all of it. */
internal class NativeProfileState(private val records:DmStateRecords) {
    companion object { const val MAX_VERIFIED=2000 }
    private val KEY_32=DmIdPatterns.KEY_32
    private val ID_16=DmIdPatterns.ID_16
    private val ISO=DmIdPatterns.ISO
    private fun generation():String? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR))
        if(raw==null) {
            val stray=records.get(DmStateKey(DmStateFamily.ACCOUNT))
            try { demand(stray==null,VaultError.CORRUPT) } finally { stray?.fill(0) }
            return null
        }
        val anchor=try { DmStateCodec.anchor(raw) } finally { raw.fill(0) }
        val account=records.get(DmStateKey(DmStateFamily.ACCOUNT)) ?: throw VaultException(VaultError.CORRUPT)
        account.fill(0);return anchor.id
    }
    private fun key(f:DmStateFamily,vararg fields:String):DmStateKey? = generation()?.let { DmStateKey(f,listOf(it)+fields) }
    private fun peer(p:String) { demand(KEY_32.matches(p),VaultError.INVALID) }
    private fun <T> read(k:DmStateKey?,decode:(ByteArray)->T):T? {
        if(k==null)return null
        val raw=records.get(k) ?: return null
        return try { decode(raw) } finally { raw.fill(0) }
    }
    private fun put(k:DmStateKey?,raw:ByteArray) {
        try { records.put(k ?: throw VaultException(VaultError.UNAVAILABLE),raw) } finally { raw.fill(0) }
    }
    private fun encode(card:ProfileCard):ByteArray {
        demand(ISO.matches(card.issued),VaultError.INVALID)
        card.photo?.let { p -> demand(KEY_32.matches(p.id) && KEY_32.matches(p.key) && p.bytes in 1..GroupRosterV2Wire.MAX_PHOTO_BYTES,VaultError.INVALID) }
        card.gift?.let { g -> demand(g.payload.isNotEmpty() && g.payload.toByteArray(Charsets.UTF_8).size<=GiftProfiles.MAX_PAYLOAD && g.sig.length==86,VaultError.INVALID) }
        card.frame?.let { demand(com.skammessenger.ratchet.GroupRosterV2Wire.FRAME.matches(it),VaultError.INVALID) }
        // Without a gift profile the record keeps its version 1 bytes (an earlier build still reads it); with a frame, version 3: the gift's presence is a flag, the frame follows.
        if(card.frame!=null)return VaultFormat.pack { int(3);text(card.issued);int(if(card.photo==null)0 else 1)
            card.photo?.let { text(it.id);text(it.key);long(it.bytes) }
            int(if(card.gift==null)0 else 1);card.gift?.let { text(it.payload);text(it.sig) };text(card.frame) }
        return VaultFormat.pack { int(if(card.gift==null)1 else 2);text(card.issued);int(if(card.photo==null)0 else 1)
            card.photo?.let { text(it.id);text(it.key);long(it.bytes) }
            card.gift?.let { int(1);text(it.payload);text(it.sig) } }
    }
    private fun decode(raw:ByteArray):ProfileCard {
        val d=VaultFormat.Decoder(raw);val version=d.int();demand(version in 1..3)
        val issued=d.text(20);val has=d.int();demand(has in 0..1)
        val photo=if(has==0)null else GroupPhoto(d.text(43),d.text(43),"image/jpeg",512,512,d.long())
        val gift=when(version) {
            1 -> null
            2 -> { demand(d.int()==1);GiftProfile(d.text(GiftProfiles.MAX_PAYLOAD),d.text(86)) }
            else -> { val flag=d.int();demand(flag in 0..1);if(flag==0)null else GiftProfile(d.text(GiftProfiles.MAX_PAYLOAD),d.text(86)) }
        }
        val frame=if(version==3)d.text(24).also { demand(com.skammessenger.ratchet.GroupRosterV2Wire.FRAME.matches(it)) } else null
        d.end()
        demand(ISO.matches(issued))
        photo?.let { demand(KEY_32.matches(it.id) && KEY_32.matches(it.key) && it.bytes in 1..GroupRosterV2Wire.MAX_PHOTO_BYTES) }
        return ProfileCard(photo,issued,gift,frame)
    }
    /** An issued time and a wall-clock time (a told device, or a finished look at all contacts). */
    private fun mark(raw:ByteArray):Pair<String,Long> {
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val issued=d.text(20);val at=d.long();d.end()
        demand(ISO.matches(issued) && at>0);return issued to at
    }
    private fun mark(issued:String,at:Long):ByteArray {
        demand(ISO.matches(issued) && at>0,VaultError.INVALID);return VaultFormat.pack { int(1);text(issued);long(at) }
    }
    /** This account's own current card, or null (never set on this phone nor told by another phone of this account). */
    fun own():ProfileCard? = read(key(DmStateFamily.OWN_PROFILE),::decode)
    fun putOwn(card:ProfileCard)=put(key(DmStateFamily.OWN_PROFILE),encode(card))
    /** The card the last finished look at all of this account's contacts was for (its issued time) and when it ended, or null. */
    fun swept():Pair<String,Long>? = read(key(DmStateFamily.OWN_PROFILE,"swept"),::mark)
    fun putSwept(issued:String,at:Long)=put(key(DmStateFamily.OWN_PROFILE,"swept"),mark(issued,at))
    /** A contact was added since the last finished look (kept here, so a restart does not lose it). */
    fun asked():Boolean = read(key(DmStateFamily.OWN_PROFILE,"asked")) { raw -> val d=VaultFormat.Decoder(raw);demand(d.int()==1);d.end();true } ?: false
    fun putAsked(on:Boolean) {
        // Without a prepared generation there is no card to tell yet: the mark is skipped, never a refusal of the contact.
        val k=key(DmStateFamily.OWN_PROFILE,"asked") ?: return
        if(on)put(k,VaultFormat.pack { int(1) }) else records.delete(k)
    }
    /** Who gets the photo from this phone; the added contacts when never chosen. */
    fun audience():PhotoAudience = read(key(DmStateFamily.OWN_PROFILE,"audience")) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val mode=d.int();demand(mode in 0..2)
        val n=d.int();demand(n in 0..PhotoAudience.MAX_EXCEPT)
        val except=(0 until n).map { d.text(43) };d.end()
        demand(except.all { KEY_32.matches(it) } && except==except.distinct().sorted());PhotoAudience(mode,except)
    } ?: PhotoAudience(PhotoAudience.CONTACTS)
    fun putAudience(a:PhotoAudience) {
        demand(a.mode in 0..2 && a.except.size<=PhotoAudience.MAX_EXCEPT && a.except.all { KEY_32.matches(it) } && a.except==a.except.distinct().sorted(),VaultError.INVALID)
        put(key(DmStateFamily.OWN_PROFILE,"audience"),VaultFormat.pack { int(1);int(a.mode);int(a.except.size);a.except.forEach { text(it) } })
    }
    /** The issued time of the last card with this account's photo this phone told [peer] ("" from a build that kept no time),
     * or null: never (so a narrower choice takes the photo back only from those who had it). */
    fun shown(peer:String):String? = issuedMark(peer,"shown")
    fun putShown(peer:String,issued:String)=putIssuedMark(peer,"shown",issued)
    /** The issued time of the last card WITHOUT the photo this phone told [peer] (it was outside the choice), or null. */
    fun bare(peer:String):String? = issuedMark(peer,"bare")
    fun putBare(peer:String,issued:String)=putIssuedMark(peer,"bare",issued)
    private fun issuedMark(peer:String,name:String):String? {
        peer(peer)
        return read(key(DmStateFamily.OWN_PROFILE,name,peer)) { raw ->
            val d=VaultFormat.Decoder(raw);val v=d.int();demand(v==1 || v==2)
            val issued=if(v==2)d.text(20) else "";d.end();demand(issued.isEmpty() || ISO.matches(issued));issued
        }
    }
    private fun putIssuedMark(peer:String,name:String,issued:String) {
        peer(peer);demand(ISO.matches(issued),VaultError.INVALID)
        val k=key(DmStateFamily.OWN_PROFILE,name,peer) ?: return
        put(k,VaultFormat.pack { int(2);text(issued) })
    }
    /** The issued time of an own card that came from another phone of this account (that phone tells the others; this one
     * tells only the account's own devices, so another phone's choice of who sees the photo is never undone here). */
    fun foreign():String? = read(key(DmStateFamily.OWN_PROFILE,"foreign")) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val issued=d.text(20);d.end();demand(ISO.matches(issued));issued }
    fun putForeign(issued:String) {
        demand(ISO.matches(issued),VaultError.INVALID)
        val k=key(DmStateFamily.OWN_PROFILE,"foreign") ?: return
        put(k,VaultFormat.pack { int(1);text(issued) })
    }
    /** What this phone last told one device, or null. */
    fun told(peer:String,device:String,epoch:Long):ProfileTold? {
        peer(peer);demand(ID_16.matches(device) && epoch in 1..GroupV2Wire.MAX_SAFE,VaultError.INVALID)
        return read(key(DmStateFamily.PROFILE_TOLD,peer,device,epoch.toString())) { raw ->
            val d=VaultFormat.Decoder(raw);val v=d.int();demand(v==2 || v==3)
            val issued=d.text(20);val at=d.long();val times=d.int()
            val variant=if(v==3)d.int() else ProfileTold.FULL;d.end()
            demand(ISO.matches(issued) && at>0 && times in 1..2 && variant in 0..3);ProfileTold(issued,at,times,variant)
        }
    }
    fun putTold(peer:String,device:String,epoch:Long,told:ProfileTold) {
        peer(peer);demand(ID_16.matches(device) && epoch in 1..GroupV2Wire.MAX_SAFE && ISO.matches(told.issued) &&
            told.at>0 && told.times in 1..2 && told.variant in 0..3,VaultError.INVALID)
        put(key(DmStateFamily.PROFILE_TOLD,peer,device,epoch.toString()),
            if(told.variant==ProfileTold.FULL)VaultFormat.pack { int(2);text(told.issued);long(told.at);int(told.times) }
            else VaultFormat.pack { int(3);text(told.issued);long(told.at);int(told.times);int(told.variant) })
    }
    /** A contact's newest card on this phone, or null. */
    fun peerCard(peer:String):ProfileCard? { peer(peer);return read(key(DmStateFamily.PEER_PROFILE,peer),::decode) }
    /** Keeps [card] when it is newer than the kept one; false when it is not (an old or repeated card changes nothing). */
    fun putPeerCard(peer:String,card:ProfileCard):Boolean {
        // An older card never replaces a newer one; at the same time only another gift profile (the caller keeps the newer).
        peerCard(peer)?.let { old -> if(old.issued>card.issued || old.issued==card.issued && (old==card || old.photo!=card.photo))return false }
        put(key(DmStateFamily.PEER_PROFILE,peer),encode(card));return true
    }
    /** The decrypted photo kept for [peer] (or this account) and the id of the photo it is, or null. */
    fun photo(peer:String):Pair<String,ByteArray>? {
        peer(peer)
        return read(key(DmStateFamily.PEER_PHOTO,peer)) { raw ->
            val d=VaultFormat.Decoder(raw);demand(d.int()==1)
            val id=d.text(43);val bytes=d.bytes(GroupRosterV2Wire.MAX_PHOTO_BYTES.toInt())
            try { d.end();demand(KEY_32.matches(id) && bytes.isNotEmpty());id to bytes } catch(e:Throwable) { bytes.fill(0);throw e }
        }
    }
    fun putPhoto(peer:String,id:String,bytes:ByteArray) {
        peer(peer);demand(KEY_32.matches(id) && bytes.size.toLong() in 1..GroupRosterV2Wire.MAX_PHOTO_BYTES,VaultError.INVALID)
        put(key(DmStateFamily.PEER_PHOTO,peer),VaultFormat.pack { int(1);text(id);bytes(bytes) })
    }
    fun removePhoto(peer:String) { peer(peer);key(DmStateFamily.PEER_PHOTO,peer)?.let { records.delete(it) } }
    /** The contacts whose security code this account compared with theirs and marked as matching (the v1 "Коды совпадают"
     * mark, here each account's own in its vault): sorted, at most [MAX_VERIFIED]. */
    fun verified():List<String> = read(key(DmStateFamily.CONTACT_VERIFIED)) { raw ->
        val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..MAX_VERIFIED)
        val peers=(0 until n).map { d.text(43) };d.end()
        demand(peers.all { KEY_32.matches(it) } && peers==peers.distinct().sorted());peers
    } ?: emptyList()
    /** Marks [peer] (or takes the mark away); false when nothing changed. */
    fun putVerified(peer:String,on:Boolean):Boolean {
        peer(peer)
        val now=verified()
        val next=(if(on)now+peer else now-peer).distinct().sorted()
        if(next==now)return false
        demand(next.size<=MAX_VERIFIED,VaultError.FULL)
        val k=key(DmStateFamily.CONTACT_VERIFIED) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(next.isEmpty())records.delete(k) else put(k,VaultFormat.pack { int(1);int(next.size);next.forEach { text(it) } })
        return true
    }
}
