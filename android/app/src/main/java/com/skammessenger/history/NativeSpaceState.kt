package com.skammessenger.history

/** This account's space records in its vault, per anchor generation -
 *  - the index of its spaces, each named by its OWNER and its id (one owner can never take another's id: review M1);
 *  - each space's accepted signed document (payload and owner signature, SpaceManifestWire);
 *  - the parts of documents still arriving (SpaceChunks): at most [MAX_PENDING] documents at once, one per space (a newer
 *  one replaces it), the oldest going first, so nobody can fill the vault with parts that never complete (review M2);
 *  - the owner's sends of a document part to a channel group's devices at a roster revision (DmSpaceShare), so a retry sends
 *  the same bytes and a later member (a new revision) still gets it;
 *  - the owner's payroll book of its own space (PayrollWire), its alone.
 * Other owners' spaces at most [MAX_FOREIGN] each. One record each; every one well inside a DM state row (129 KB). */
internal class NativeSpaceState(private val records:DmStateRecords) {
    companion object {
        const val MAX_SPACES=50
        const val MAX_FOREIGN=5
        const val MAX_PENDING=8
        const val MAX_DOC=70*1024
        const val MAX_BOOK=120*1024
        private val SPACE=Regex("[A-Za-z0-9_-]{22}")
        private val ACCOUNT=Regex("[A-Za-z0-9_-]{43}")
        private val HASH=Regex("[0-9a-f]{64}")
        private val SIG=Regex("[A-Za-z0-9_-]{86}")
        private val PARTS=com.skammessenger.spaces.SpaceChunks.MAX_PARTS
    }
    data class Pending(val owner:String,val space:String,val hash:String,val count:Int)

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
    private fun key(family:DmStateFamily,vararg fields:String)=generation()?.let { DmStateKey(family,listOf(it)+fields) }
    private fun needKey(family:DmStateFamily,vararg fields:String)=key(family,*fields) ?: throw VaultException(VaultError.UNAVAILABLE)
    private fun id(owner:String,space:String) { demand(ACCOUNT.matches(owner) && SPACE.matches(space),VaultError.INVALID) }

    /** The spaces kept: (owner, id). */
    fun spaces():List<Pair<String,String>> {
        val raw=records.get(key(DmStateFamily.SPACE_INDEX,"spaces") ?: return emptyList()) ?: return emptyList()
        return try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==2);val n=d.int();demand(n in 1..MAX_SPACES)
            val out=List(n) { d.text(43) to d.text(22) };d.end()
            demand(out.all { ACCOUNT.matches(it.first) && SPACE.matches(it.second) } && out.toSet().size==out.size,VaultError.CORRUPT);out
        } finally { raw.fill(0) }
    }
    private fun putIndex(ids:List<Pair<String,String>>) {
        val k=needKey(DmStateFamily.SPACE_INDEX,"spaces")
        demand(ids.size<=MAX_SPACES,VaultError.FULL)
        if(ids.isEmpty()) { records.delete(k);return }
        val raw=VaultFormat.pack { int(2);int(ids.size);ids.forEach { text(it.first);text(it.second) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }

    fun doc(owner:String,space:String):Pair<String,String>? {
        id(owner,space)
        val raw=records.get(key(DmStateFamily.SPACE_DOC,owner,space) ?: return null) ?: return null
        return try { val d=VaultFormat.Decoder(raw);demand(d.int()==1);val p=d.text(MAX_DOC);val s=d.text(86);d.end();p to s } finally { raw.fill(0) }
    }
    /** Keeps [owner]'s document of [space] (the caller opened it and checked it follows the kept one). [self]: this account
     * (its own spaces are not limited by [MAX_FOREIGN]). */
    fun putDoc(owner:String,space:String,payload:String,sig:String,self:String) {
        id(owner,space);demand(SIG.matches(sig) && payload.toByteArray(Charsets.UTF_8).size in 2..MAX_DOC,VaultError.INVALID)
        val ids=spaces()
        if(owner to space !in ids) {
            demand(owner==self || ids.count { it.first==owner }<MAX_FOREIGN,VaultError.FULL)
            putIndex(ids+(owner to space))
        }
        val raw=VaultFormat.pack { int(1);text(payload);text(sig) }
        try { records.put(needKey(DmStateFamily.SPACE_DOC,owner,space),raw) } finally { raw.fill(0) }
    }
    /** Forgets [owner]'s [space] (its document; its payroll book too when it is [self]'s own). */
    fun forget(owner:String,space:String,self:String) {
        id(owner,space)
        key(DmStateFamily.SPACE_DOC,owner,space)?.let { records.delete(it) }
        if(owner==self)key(DmStateFamily.PAYROLL_BOOK,space)?.let { records.delete(it) }
        putIndex(spaces()-(owner to space))
    }

    // ---- parts still arriving ----
    fun pending():List<Pending> {
        val raw=records.get(key(DmStateFamily.SPACE_INDEX,"pending") ?: return emptyList()) ?: return emptyList()
        return try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..MAX_PENDING)
            val out=List(n) { Pending(d.text(43),d.text(22),d.text(64),d.int()) };d.end()
            demand(out.all { ACCOUNT.matches(it.owner) && SPACE.matches(it.space) && HASH.matches(it.hash) && it.count in 1..PARTS },VaultError.CORRUPT);out
        } finally { raw.fill(0) }
    }
    private fun putPending(list:List<Pending>) {
        val k=needKey(DmStateFamily.SPACE_INDEX,"pending")
        if(list.isEmpty()) { records.delete(k);return }
        val raw=VaultFormat.pack { int(1);int(list.size);list.forEach { text(it.owner);text(it.space);text(it.hash);int(it.count) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
    private fun dropAll(p:Pending) { for(i in 0 until p.count)key(DmStateFamily.SPACE_PART,p.owner,p.space,p.hash,i.toString())?.let { records.delete(it) } }
    /** Keeps part [index] of [owner]'s document [hash] of [space]: another document of that space still arriving is dropped
     * (only the newest counts), and beyond [MAX_PENDING] the oldest one goes. */
    fun putPart(owner:String,space:String,hash:String,index:Int,count:Int,text:String) {
        id(owner,space);demand(HASH.matches(hash) && count in 1..PARTS && index in 0 until count &&
            text.toByteArray(Charsets.UTF_8).size in 1..com.skammessenger.spaces.SpaceChunks.PART,VaultError.INVALID)
        var list=pending()
        val same=list.firstOrNull { it.owner==owner && it.space==space }
        if(same==null || same.hash!=hash || same.count!=count) {
            same?.let { dropAll(it);list=list-it }
            list=list+Pending(owner,space,hash,count)
            while(list.size>MAX_PENDING) { dropAll(list.first());list=list.drop(1) }
            putPending(list)
        }
        val raw=VaultFormat.pack { int(1);text(text) }
        try { records.put(needKey(DmStateFamily.SPACE_PART,owner,space,hash,index.toString()),raw) } finally { raw.fill(0) }
    }
    fun part(owner:String,space:String,hash:String,index:Int):String? {
        id(owner,space);demand(HASH.matches(hash) && index in 0 until PARTS,VaultError.INVALID)
        val raw=records.get(key(DmStateFamily.SPACE_PART,owner,space,hash,index.toString()) ?: return null) ?: return null
        return try { val d=VaultFormat.Decoder(raw);demand(d.int()==1);val t=d.text(com.skammessenger.spaces.SpaceChunks.PART);d.end();t } finally { raw.fill(0) }
    }
    /** The parts of [owner]'s [space] go (assembled, or refused). */
    fun dropParts(owner:String,space:String) {
        val list=pending();val p=list.firstOrNull { it.owner==owner && it.space==space } ?: return
        dropAll(p);putPending(list-p)
    }

    // ---- the owner's sends ----
    fun share(group:Long,hash:String,index:Int,roster:Long):DmSpaceShare? {
        demand(HASH.matches(hash),VaultError.INVALID)
        val raw=records.get(key(DmStateFamily.SPACE_SHARE,group.toString(),hash,index.toString(),roster.toString()) ?: return null) ?: return null
        return try { DmSpaceShareCodec.decode(raw) } finally { raw.fill(0) }
    }
    /** Written once per (group, document, part, roster revision): the devices it was prepared for. */
    fun putShare(value:DmSpaceShare) {
        demand(share(value.group,value.hash,value.index,value.rosterRevision)==null,VaultError.CONFLICT)
        val raw=DmSpaceShareCodec.encode(value)
        try { records.put(needKey(DmStateFamily.SPACE_SHARE,value.group.toString(),value.hash,value.index.toString(),value.rosterRevision.toString()),raw) }
        finally { raw.fill(0) }
    }

    // ---- the owner's payroll book (own spaces only: keyed by the space) ----
    fun payrollBook(space:String):String? {
        demand(SPACE.matches(space),VaultError.INVALID)
        val raw=records.get(key(DmStateFamily.PAYROLL_BOOK,space) ?: return null) ?: return null
        return try { val d=VaultFormat.Decoder(raw);demand(d.int()==1);val t=d.text(MAX_BOOK);d.end();t } finally { raw.fill(0) }
    }
    fun putPayrollBook(space:String,text:String?) {
        demand(SPACE.matches(space),VaultError.INVALID)
        val k=needKey(DmStateFamily.PAYROLL_BOOK,space)
        if(text==null) { records.delete(k);return }
        demand(text.toByteArray(Charsets.UTF_8).size in 2..MAX_BOOK,VaultError.FULL)
        val raw=VaultFormat.pack { int(1);text(text) }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}

/** One part [index] of space document [hash] sent to every device of channel group [group]'s roster [rosterRevision]: each
 * device's prepared DM packet ([DmKeyShareTarget.envelopeId]). */
internal data class DmSpaceShare(val group:Long,val hash:String,val index:Int,val rosterRevision:Long,val at:Long,val targets:List<DmKeyShareTarget>)

/** Version 1: int version, long group, text hash, int index, long rosterRevision, long at, int count, then per target text
 * account, text device, long epoch, text envelopeId (sorted by account, then device), as DmGroupKeyShareCodec. */
internal object DmSpaceShareCodec {
    private const val VERSION=1
    private const val SAFE=9007199254740991L
    private const val MAX_BYTES=120*1024
    private val ACCOUNT=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HASH=Regex("[0-9a-f]{64}")
    fun validate(v:DmSpaceShare) {
        demand(v.group in 1..SAFE && HASH.matches(v.hash) && v.index in 0 until com.skammessenger.spaces.SpaceChunks.MAX_PARTS &&
            v.rosterRevision in 1..SAFE && v.at in 0..SAFE && v.targets.size in 0..DmGroupKeyShareCodec.MAX_TARGETS,VaultError.INVALID)
        demand(v.targets.all { ACCOUNT.matches(it.account) && ID.matches(it.device) && it.epoch in 1..SAFE && ID.matches(it.envelopeId) },VaultError.INVALID)
        demand(v.targets.zipWithNext().all { (a,b) -> a.account<b.account || (a.account==b.account && a.device<b.device) } &&
            v.targets.map { it.envelopeId }.toSet().size==v.targets.size,VaultError.INVALID)
    }
    fun encode(v:DmSpaceShare):ByteArray {
        validate(v)
        val raw=VaultFormat.pack {
            int(VERSION);long(v.group);text(v.hash);int(v.index);long(v.rosterRevision);long(v.at);int(v.targets.size)
            v.targets.forEach { text(it.account);text(it.device);long(it.epoch);text(it.envelopeId) }
        }
        if(raw.size !in 1..MAX_BYTES) { raw.fill(0);throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw:ByteArray):DmSpaceShare {
        demand(raw.size in 1..MAX_BYTES)
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==VERSION)
        val group=d.long();val hash=d.text(64);val index=d.int();val revision=d.long();val at=d.long()
        val count=d.int();demand(count in 0..DmGroupKeyShareCodec.MAX_TARGETS)
        val targets=List(count) { DmKeyShareTarget(d.text(43),d.text(22),d.long(),d.text(22)) }
        d.end()
        val value=DmSpaceShare(group,hash,index,revision,at,targets)
        try { validate(value) } catch(e:VaultException) { if(e.code==VaultError.INVALID)throw VaultException(VaultError.CORRUPT);throw e }
        return value
    }
}
