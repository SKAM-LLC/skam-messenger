package com.skammessenger.history

/** Review 2026-10-25: one chat's list of short entries (message ids, decisions) in parts of [PER_PART], so a long list never
 * outgrows one vault record (MAX_ENVELOPE) and nothing old has to go. Part i is keyed (generation, chat, i); a write replaces
 * every part. Inside the caller's one vault transaction. */
internal class ChunkedChatList(private val records:DmStateRecords,private val family:DmStateFamily) {
    companion object {
        const val PER_PART=1000
        const val MAX_PARTS=40
        const val MAX=PER_PART*MAX_PARTS
    }
    private fun key(generation:String,chat:String,part:Int)=DmStateKey(family,listOf(generation,chat,part.toString()))
    /** Every entry in the order written; [valid] checks each. */
    fun read(generation:String,chat:String,valid:(String)->Boolean):List<String> {
        val out=ArrayList<String>()
        for(part in 0 until MAX_PARTS) {
            val raw=records.get(key(generation,chat,part)) ?: break
            try {
                val d=VaultFormat.Decoder(raw);demand(d.int()==1);val n=d.int();demand(n in 1..PER_PART)
                repeat(n) { out.add(d.text(80).also { demand(valid(it)) }) }
                d.end()
            } finally { raw.fill(0) }
        }
        return out
    }
    fun write(generation:String,chat:String,entries:List<String>) {
        demand(entries.size<=MAX,VaultError.INVALID)
        for(part in 0 until MAX_PARTS)records.delete(key(generation,chat,part))
        entries.chunked(PER_PART).forEachIndexed { part,chunk ->
            val raw=VaultFormat.pack { int(1);int(chunk.size);chunk.forEach { text(it) } }
            try { records.put(key(generation,chat,part),raw) } finally { raw.fill(0) }
        }
    }
}
