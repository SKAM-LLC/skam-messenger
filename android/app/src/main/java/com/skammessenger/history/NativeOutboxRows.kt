package com.skammessenger.history

/** v2 sends waiting in the page's outbox (2026-10-08: an unfinished attachment send survives closing the app, as in v1): the
 * page's own rows (opaque JSON: target, caption, parts with their keys) in this account's vault, in the order they were queued.
 * One record per anchor generation; the parts' encrypted boxes are NativeHistoryStore media of their own. */
internal class NativeOutboxRows(private val records:DmStateRecords) {
    companion object {
        const val MAX_ROWS=64
        const val MAX_ROW=32*1024
        const val MAX_TOTAL=480*1024
        val ROW_ID=Regex("[0-9a-f]{48}")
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
    private fun key()=generation()?.let { DmStateKey(DmStateFamily.OUTBOX_ROWS,listOf(it)) }
    fun rows():List<Pair<String,String>> {
        val k=key() ?: return emptyList()
        val raw=records.get(k) ?: return emptyList()
        return try {
            val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..MAX_ROWS)
            val out=(0 until n).map { d.text(48) to d.text(MAX_ROW) };d.end()
            demand(out.all { ROW_ID.matches(it.first) } && out.map { it.first }.toSet().size==out.size);out
        } finally { raw.fill(0) }
    }
    private fun write(rows:List<Pair<String,String>>) {
        val k=key() ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(rows.size<=MAX_ROWS && rows.sumOf { it.second.toByteArray(Charsets.UTF_8).size }<=MAX_TOTAL,VaultError.FULL)
        if(rows.isEmpty()) { records.delete(k);return }
        val raw=VaultFormat.pack { int(1);int(rows.size);rows.forEach { (id,json) -> text(id);text(json) } }
        try { records.put(k,raw) } finally { raw.fill(0) }
    }
    /** Adds row [id] at the end, or replaces it where it stands. */
    fun put(id:String,json:String) {
        demand(ROW_ID.matches(id) && json.toByteArray(Charsets.UTF_8).size in 2..MAX_ROW && json.startsWith("{") && json.endsWith("}"),VaultError.INVALID)
        val now=rows();val i=now.indexOfFirst { it.first==id }
        write(if(i<0)now+(id to json) else now.mapIndexed { n,row -> if(n==i)id to json else row })
    }
    fun remove(id:String):Boolean {
        demand(ROW_ID.matches(id),VaultError.INVALID)
        val now=rows();if(now.none { it.first==id })return false
        write(now.filter { it.first!=id });return true
    }
}
