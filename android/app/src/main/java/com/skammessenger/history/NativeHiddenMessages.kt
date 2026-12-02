package com.skammessenger.history

/** The messages this account removed from its own view of a chat - their ids
 * («author:logicalId») per chat («dm:<peer>», «group:<id>»), in its encrypted vault. Keyed by the anchor generation like the
 * outbox rows, so an erased or replaced account never reads the previous one's; kept in parts (ChunkedChatList). */
internal class NativeHiddenMessages(private val records:DmStateRecords) {
    companion object {
        private val CHAT=Regex("dm:[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]|group:[1-9][0-9]{0,15}")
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
    /** The first builds kept one record a chat; read once more, gone with the next write. */
    private fun legacyKey(generation:String,chat:String)=DmStateKey(DmStateFamily.HIDDEN_MESSAGES,listOf(generation,chat))
    private val parts=ChunkedChatList(records,DmStateFamily.HIDDEN_MESSAGES)
    private fun legacy(generation:String,chat:String):List<String> {
        val raw=records.get(legacyKey(generation,chat)) ?: return emptyList()
        try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..ChunkedChatList.PER_PART*2)
            val out=ArrayList<String>();repeat(n) { out.add(d.text(70).also { demand(ID.matches(it)) }) };d.end();return out
        } finally { raw.fill(0) }
    }
    fun ids(chat:String):Set<String> {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return emptySet()
        return LinkedHashSet(parts.read(g,chat) { ID.matches(it) }.ifEmpty { legacy(g,chat) })
    }
    /** [ids] added to the chat's hidden ones (inside the caller's one vault transaction); every one is kept. */
    fun add(chat:String,ids:Collection<String>) {
        demand(ids.isNotEmpty() && ids.all { ID.matches(it) },VaultError.INVALID)
        val g=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        val all=LinkedHashSet(ids(chat));all.addAll(ids)
        demand(all.size<=ChunkedChatList.MAX,VaultError.INVALID)
        parts.write(g,chat,all.toList());records.delete(legacyKey(g,chat))
    }
}
