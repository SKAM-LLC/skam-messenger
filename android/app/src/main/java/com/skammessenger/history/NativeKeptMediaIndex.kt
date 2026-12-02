package com.skammessenger.history

/** One kept attachment in an account's index: its media id, its box's size and when it was kept. */
internal data class KeptMediaEntry(val id:String,val size:Int,val at:Long)

/** v2 attachments kept on the phone: this account's index of them, oldest first, so their total
 * stays within a cap (the oldest go first) and the person can see and clear what is kept. One record per anchor generation;
 * the boxes themselves are NativeHistoryStore media. */
internal class NativeKeptMediaIndex(private val records:DmStateRecords) {
    companion object { const val MAX_ENTRIES=1500 }
    private val ID=DmIdPatterns.CHARS_43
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
    private fun key()=generation()?.let { DmStateKey(DmStateFamily.KEPT_MEDIA,listOf(it)) }
    fun entries():List<KeptMediaEntry> {
        val k=key() ?: return emptyList()
        val raw=records.get(k) ?: return emptyList()
        return try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..MAX_ENTRIES)
            val out=(0 until n).map { KeptMediaEntry(d.text(43),d.int(),d.long()) };d.end()
            demand(out.all { ID.matches(it.id) && it.size>0 && it.at>0 } && out.map { it.id }.toSet().size==out.size);out
        } finally { raw.fill(0) }
    }
    fun put(entries:List<KeptMediaEntry>) {
        val k=key() ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(entries.size<=MAX_ENTRIES && entries.all { ID.matches(it.id) && it.size>0 && it.at>0 } &&
            entries.map { it.id }.toSet().size==entries.size,VaultError.INVALID)
        if(entries.isEmpty()) { records.delete(k);return }
        val raw=VaultFormat.pack { int(1);int(entries.size);entries.forEach { e -> text(e.id);int(e.size);long(e.at) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
}
