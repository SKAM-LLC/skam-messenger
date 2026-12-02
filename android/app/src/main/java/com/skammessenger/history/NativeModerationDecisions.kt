package com.skammessenger.history

/** Review 2026-10-25 (2026-10-25 «удалить для всех»): whether this phone took a group's «remove» of another's message or
 * its «clear» - decided once, when the row was first folded, against who was the owner or an administrator with that right
 * then; kept so an administrator who later leaves, is demoted or loses the right never brings the history back, and a member
 * promoted later never makes an old row count. Per chat («group:<id>») in the encrypted vault, keyed by the anchor generation
 * like the outbox rows; kept in parts (ChunkedChatList), never dropped. */
internal class NativeModerationDecisions(private val records:DmStateRecords) {
    companion object {
        private val CHAT=Regex("group:[1-9][0-9]{0,15}")
        private val ID=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]:[A-Za-z0-9_-]{21}[AQgw]")
    }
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
    private fun legacyKey(generation:String,chat:String)=DmStateKey(DmStateFamily.MODERATION_DECISIONS,listOf(generation,chat))
    private val parts=ChunkedChatList(records,DmStateFamily.MODERATION_DECISIONS)
    /** An entry: "1" or "0" (it counted or not) then the row id. */
    private fun valid(e:String)=e.length>1 && (e[0]=='0' || e[0]=='1') && ID.matches(e.substring(1))
    private fun legacy(generation:String,chat:String):Map<String,Boolean> {
        val raw=records.get(legacyKey(generation,chat)) ?: return emptyMap()
        try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..ChunkedChatList.PER_PART*3)
            val out=LinkedHashMap<String,Boolean>()
            repeat(n) { val id=d.text(70);demand(ID.matches(id));val v=d.int();demand(v in 0..1);out[id]=v==1 }
            d.end();return out
        } finally { raw.fill(0) }
    }
    /** Each decided row id: true when it counted. */
    fun decisions(chat:String):Map<String,Boolean> {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return emptyMap()
        val stored=parts.read(g,chat,::valid)
        if(stored.isEmpty())return legacy(g,chat)
        return stored.associateTo(LinkedHashMap()) { it.substring(1) to (it[0]=='1') }
    }
    /** [decided] added; a row already decided keeps its first decision; every decision is kept. */
    fun add(chat:String,decided:Map<String,Boolean>) {
        demand(decided.isNotEmpty() && decided.keys.all { ID.matches(it) },VaultError.INVALID)
        val g=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        val all=LinkedHashMap(decisions(chat))
        for((id,v) in decided) if(id !in all)all[id]=v
        demand(all.size<=ChunkedChatList.MAX,VaultError.INVALID)
        parts.write(g,chat,all.map { (id,v) -> (if(v)"1" else "0")+id });records.delete(legacyKey(g,chat))
    }
}
