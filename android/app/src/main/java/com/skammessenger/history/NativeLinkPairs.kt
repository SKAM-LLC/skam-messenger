package com.skammessenger.history

/**
 * The link key halves of this device and one device of a
 * contact - [mine] made here once, [theirs] when that device's came (LinkKeyWire), and when this device last told its own to
 * that one ([toldAt], 0 not yet). Both halves make the pair's key (link/LinkProof); nothing of it ever reaches the server in
 * the clear.
 */
internal class LinkHalves(val device:String,val mine:ByteArray,val theirs:ByteArray?,val toldAt:Long) {
    fun wipe() { mine.fill(0);theirs?.fill(0) }
}

/** Links without the internet (stage 1 step 4): the attachments handed over the direct link before the server could take them,
 * (media id, kind) - uploaded once the server is back (the id is the box's SHA-256, so the server names the same file then). One
 * record for the account, in its FULL transaction; an anchor change isolates it as it does the pair keys. */
internal class NativeLinkUploads(private val records:DmStateRecords) {
    companion object { const val MAX=64;val KINDS=setOf("photo","voice","gif","file") }
    private val ID=DmIdPatterns.CHARS_43
    private fun key():DmStateKey? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        val anchor=try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
        return DmStateKey(DmStateFamily.LINK_UPLOADS,listOf(anchor))
    }
    fun get():List<Pair<String,String>> {
        val raw=key()?.let { records.get(it) } ?: return emptyList()
        try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 0..MAX)
            val out=ArrayList<Pair<String,String>>(n)
            repeat(n) { val id=d.text(43);val kind=d.text(8);demand(ID.matches(id) && kind in KINDS);out.add(id to kind) }
            d.end();return out
        } finally { raw.fill(0) }
    }
    fun put(list:List<Pair<String,String>>) {
        demand(list.size<=MAX && list.map { it.first }.toSet().size==list.size && list.all { ID.matches(it.first) && it.second in KINDS },VaultError.INVALID)
        val k=key() ?: throw VaultException(VaultError.UNAVAILABLE)
        if(list.isEmpty()) { records.delete(k);return }
        val raw=VaultFormat.pack { int(1);int(list.size);for((id,kind) in list) { text(id);text(kind) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}

/** Links without the internet (stage 1 step 4): what the server last said a contact takes from this account (its privacy_check:
 * bit 1 messages, 2 media, 4 voice) - asked again whenever the server can be reached; without it, with the contact nearby, a
 * photo or a voice message goes only when this answer allows it. One record a contact. */
internal class NativeLinkPermits(private val records:DmStateRecords) {
    private val KEY_32=DmIdPatterns.KEY_32
    private fun key(peer:String):DmStateKey? {
        demand(KEY_32.matches(peer),VaultError.INVALID)
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        val anchor=try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
        return DmStateKey(DmStateFamily.LINK_PERMITS,listOf(anchor,peer))
    }
    fun get(peer:String):Int? {
        val raw=key(peer)?.let { records.get(it) } ?: return null
        try { val d=VaultFormat.Decoder(raw);demand(d.int()==1);val bits=d.int();demand(bits in 0..7);d.long();d.end();return bits } finally { raw.fill(0) }
    }
    fun put(peer:String,bits:Int,at:Long) {
        demand(bits in 0..7 && at>=0,VaultError.INVALID)
        val k=key(peer) ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=VaultFormat.pack { int(1);int(bits);long(at) }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}

/** Links without the internet: the way chosen for a contact (LinkMode's code), kept beside the pair for the send queue:
 * «Только Bluetooth» / «Только Wi-Fi» send nothing through the server to a device paired over the link. */
internal class NativeLinkModes(private val records:DmStateRecords) {
    private val KEY_32=DmIdPatterns.KEY_32
    private fun key(peer:String):DmStateKey? {
        demand(KEY_32.matches(peer),VaultError.INVALID)
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        val anchor=try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
        return DmStateKey(DmStateFamily.LINK_MODE,listOf(anchor,peer))
    }
    /** 0 none (internet only), 2 «Только Bluetooth», 3 «Только Wi-Fi», 4 «Авто» chosen. */
    fun get(peer:String):Long=read(peer).first
    /** When that way was chosen (ms; 0 for none, or for a record of the first format): a proposal of the same way made again
     * later is another message, not a duplicate of the first. */
    fun since(peer:String):Long=read(peer).second
    private fun read(peer:String):Pair<Long,Long> {
        val raw=key(peer)?.let { records.get(it) } ?: return 0L to 0L
        try { val d=VaultFormat.Decoder(raw);val v=d.int();demand(v==1 || v==2);val code=d.long();demand(code in 0..4)
            val at=if(v==2)d.long() else 0L;demand(at>=0);d.end();return code to at } finally { raw.fill(0) }
    }
    fun put(peer:String,code:Long,at:Long) {
        demand(code in 0..4 && at>=0,VaultError.INVALID)
        val k=key(peer) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(code==0L) records.delete(k) else {
            val raw=VaultFormat.pack { int(2);long(code);long(at) }
            try { records.put(k,raw) } finally { raw.fill(0) }
        }
        // The list of chosen ones moves with the way, in the same transaction - once it was made ([makeChosen]).
        val list=chosen() ?: return
        val next=if(code==0L)list-peer else if(peer in list)list else list+peer
        if(next!=list)writeChosen(next)
    }
    /** 2026-11-26 (emulator 2.6 s, S23 ~1 s at every sign-in: the link's gate read every contact and every chat to learn
     * whether any way was chosen at all): the accounts with a way chosen, one record beside the ways - null until it is made
     * ([makeChosen], once from the ways themselves); [put] keeps it after that. */
    private fun chosenKey():DmStateKey? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        val anchor=try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
        return DmStateKey(DmStateFamily.LINK_MODE,listOf(anchor,CHOSEN))
    }
    fun chosen():List<String>? {
        val raw=chosenKey()?.let { records.get(it) } ?: return null
        try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1,VaultError.CORRUPT);val n=d.int();demand(n in 0..CHOSEN_MAX,VaultError.CORRUPT)
            val out=ArrayList<String>(n)
            repeat(n) { val peer=d.text(43);demand(KEY_32.matches(peer),VaultError.CORRUPT);out.add(peer) }
            d.end();return out
        } finally { raw.fill(0) }
    }
    /** The list made whole: [peers] are the accounts whose way is not none (the caller read them in this transaction). */
    fun makeChosen(peers:List<String>) {
        demand(peers.size<=CHOSEN_MAX && peers.all { KEY_32.matches(it) } && peers.toSet().size==peers.size,VaultError.INVALID)
        writeChosen(peers)
    }
    private fun writeChosen(peers:List<String>) {
        val k=chosenKey() ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=VaultFormat.pack { int(1);int(peers.size);peers.forEach { text(it) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
    private companion object {
        /** The list's own field (no account id: those are 43 characters of base64url). */
        const val CHOSEN="chosen"
        const val CHOSEN_MAX=2000
    }
}

/** A contact's proposed way [proposed] is offered to this phone's person (the chat's invitation) when no way is chosen here
 * ([mine] 0), or when both are «Только …» and on different media. */
internal fun linkWaysDiffer(mine:Long,proposed:Long):Boolean = mine !in 2L..4L || (mine in 2L..3L && proposed in 2L..3L && proposed!=mine)

/** A contact proposed a direct way (its link-key half came) and this phone's person has not chosen one for it -
 * the proposal (2 Bluetooth, 3 Wi-Fi, 4 «Авто») waits as the chat's invitation; their «Подключить» answers it. */
internal class NativeLinkInvites(private val records:DmStateRecords) {
    private val KEY_32=DmIdPatterns.KEY_32
    private fun key(peer:String):DmStateKey? {
        demand(KEY_32.matches(peer),VaultError.INVALID)
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        val anchor=try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
        return DmStateKey(DmStateFamily.LINK_INVITE,listOf(anchor,peer))
    }
    fun get(peer:String):Long? {
        val raw=key(peer)?.let { records.get(it) } ?: return null
        try { val d=VaultFormat.Decoder(raw);demand(d.int()==1);val code=d.long();demand(code in 2..4);d.long();d.end();return code } finally { raw.fill(0) }
    }
    fun put(peer:String,code:Long?,at:Long) {
        val k=key(peer) ?: throw VaultException(VaultError.UNAVAILABLE)
        if(code==null) { records.delete(k);return }
        demand(code in 2..4 && at>=0,VaultError.INVALID)
        val raw=VaultFormat.pack { int(1);long(code);long(at) }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}

/** The link halves of each contact, one record a contact (all of its devices), in the account's FULL transaction; an anchor
 * change isolates them as it does the profile cards (NativeProfileState). */
internal class NativeLinkPairs(private val records:DmStateRecords) {
    companion object { const val MAX_DEVICES=64 }
    private val KEY_32=DmIdPatterns.KEY_32
    private val ID_16=DmIdPatterns.ID_16
    private fun generation():String? {
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR)) ?: return null
        return try { DmStateCodec.anchor(raw).id } finally { raw.fill(0) }
    }
    private fun key(peer:String):DmStateKey? {
        demand(KEY_32.matches(peer),VaultError.INVALID)
        return generation()?.let { DmStateKey(DmStateFamily.LINK_PAIR,listOf(it,peer)) }
    }
    fun get(peer:String):List<LinkHalves> {
        val raw=key(peer)?.let { records.get(it) } ?: return emptyList()
        try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 0..MAX_DEVICES)
            val out=ArrayList<LinkHalves>(n)
            repeat(n) {
                val device=d.text(22);demand(ID_16.matches(device))
                val mine=d.bytes(32);demand(mine.size==32)
                val has=d.int();demand(has in 0..1)
                val theirs=if(has==1)d.bytes(32).also { demand(it.size==32) } else null
                out.add(LinkHalves(device,mine,theirs,d.long()))
            }
            d.end();return out
        } finally { raw.fill(0) }
    }
    /** [peer]'s halves gone (its way set to «Только интернет»): this phone proves itself to it no more. */
    fun forget(peer:String) { key(peer)?.let { records.delete(it) } }
    fun put(peer:String,halves:List<LinkHalves>) {
        demand(halves.size<=MAX_DEVICES && halves.map { it.device }.toSet().size==halves.size,VaultError.INVALID)
        halves.forEach { demand(ID_16.matches(it.device) && it.mine.size==32 && (it.theirs==null || it.theirs.size==32) && it.toldAt>=0,VaultError.INVALID) }
        val k=key(peer) ?: throw VaultException(VaultError.UNAVAILABLE)
        val raw=VaultFormat.pack { int(1);int(halves.size)
            for(h in halves) { text(h.device);bytes(h.mine);int(if(h.theirs==null)0 else 1);h.theirs?.let { bytes(it) };long(h.toldAt) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}
