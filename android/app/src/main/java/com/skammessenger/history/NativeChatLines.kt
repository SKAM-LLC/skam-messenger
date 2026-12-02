package com.skammessenger.history

import com.skammessenger.chats.ChatLines
import com.skammessenger.chats.ChatSummary
import com.skammessenger.chats.NativeRow

/**
 * Each chat's list line, kept in the
 * vault in the same transaction as what changes it, and a journal of the chats whose line changed. The vault never folds:
 * the next stored row moves a line on where that is certain (ChatLines.step); anything else marks it stale (no line) for the
 * list to fold again from the chat's tail and put back ([put], only over the version it read). Keyed by the anchor
 * generation like the hidden messages, so an erased or replaced account never reads the previous one's. Inside the
 * caller's one vault transaction; the journal is written once at its end ([flush]).
 */
internal class NativeChatLines(private val records:DmStateRecords,private val shared:Journals?=null) {
    /** The journal of one batch of transactions (state.batch: up to hundreds of received messages), kept in memory and written
     * once at its end ([NativeDmStateStore.batch]) instead of once a message - 2026-11-23, intake speed. */
    class Journals { var journal:Journal?=null;val changed=LinkedHashSet<String>() }
    companion object {
        private val CHAT=Regex("dm:[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]|group:[1-9][0-9]{0,15}")
        private val ID=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]:[A-Za-z0-9_-]{21}[AQgw]")
        /** Chats the journal names; more changed since the list last read it -> the list reads every line. */
        const val RECENT_MAX=64
        private const val FORMAT=3
        /** The journal's own format: FORMAT's fields and the newest version that left the ring (2026-11-24). */
        private const val JOURNAL_FORMAT=4
        /** Journal entries read at most (a later build may keep more; the list then reads every line). */
        private const val RECENT_READ=1024
        private const val LINE_MAX=16_384
    }
    /** A chat's kept line: [line] null while it is stale (to be folded again), the [version] of its last change, the marks it
     * was folded with ([seen], [cleared]) and the ids of messages not stored yet that an earlier revision waits on.
     * [volatile]: what it shows also hangs on the clock or on settings (auto-delete, invitation cards) - the list folds it
     * again now and then; [ttlMax]: the longest auto-delete time the chat ever set; [overflow]: more than PENDING_MAX ids
     * waited at once - every later row folds it again; [policy]: the incoming choice the list folded a direct chat with (its
     * version: the line is used only under the same one). */
    class Kept(val line:ChatSummary.Line?,val version:Long,val seen:Long,val cleared:Long,val pending:Set<String>,
               val volatile:Boolean=false,val ttlMax:Long=0L,val overflow:Boolean=false,val policy:String="")
    /** The newest [version], the chats changed lately with the version of their change, oldest first, and the newest version
     * that left that ring ([evicted]; 0: none) - a chat the ring does not name changed at that version at the latest. */
    class Journal(val version:Long,val recent:List<Pair<String,Long>>,val evicted:Long=0L)

    private val own=Journals()
    private val state get()=shared ?: own
    private var journal:Journal?
        get()=state.journal
        set(v) { state.journal=v }
    private val changed get()=state.changed

    private var gen:String?=null;private var genRead=false
    /** The anchor generation, read once a transaction; whether the account record is there is checked without decrypting it
     * (it is up to 4 MiB and this runs for every stored message). */
    private fun generation():String? {
        if(genRead)return gen
        val raw=records.get(DmStateKey(DmStateFamily.ANCHOR))
        gen=if(raw==null) { demand(!records.has(DmStateKey(DmStateFamily.ACCOUNT)),VaultError.CORRUPT);null }
        else { val anchor=try { DmStateCodec.anchor(raw) } finally { raw.fill(0) }
            demand(records.has(DmStateKey(DmStateFamily.ACCOUNT)),VaultError.CORRUPT);anchor.id }
        genRead=true;return gen
    }
    private fun lineKey(g:String,chat:String)=DmStateKey(DmStateFamily.CHAT_LINE,listOf(g,chat))
    private fun journalKey(g:String)=DmStateKey(DmStateFamily.CHAT_LINES_JOURNAL,listOf(g))

    private fun decode(raw:ByteArray):Kept {
        val d=VaultFormat.Decoder(raw);demand(d.int()==FORMAT,VaultError.CORRUPT)
        val version=d.long();val seen=d.long();val cleared=d.long()
        val bytes=d.bytes(LINE_MAX)
        val line=try { if(bytes.isEmpty())null else ChatLines.decode(bytes) } finally { bytes.fill(0) }
        val n=d.int();demand(n in 0..ChatLines.PENDING_MAX,VaultError.CORRUPT)
        val pending=LinkedHashSet<String>();repeat(n) { pending.add(d.text(70).also { demand(ID.matches(it),VaultError.CORRUPT) }) }
        val flags=d.int();val ttlMax=d.long();val policy=d.text(128)
        d.end();demand(version>=0L && ttlMax>=0L && flags in 0..3,VaultError.CORRUPT)
        return Kept(line,version,seen,cleared,pending,flags and 1!=0,ttlMax,flags and 2!=0,policy)
    }
    private fun encode(k:Kept):ByteArray = VaultFormat.Encoder().use { e ->
        e.int(FORMAT);e.long(k.version);e.long(k.seen);e.long(k.cleared)
        val bytes=k.line?.let { ChatLines.encode(it) } ?: byteArrayOf()
        try { demand(bytes.size<=LINE_MAX,VaultError.INVALID);e.bytes(bytes) } finally { bytes.fill(0) }
        e.int(k.pending.size);k.pending.forEach { e.text(it) }
        e.int((if(k.volatile)1 else 0) or (if(k.overflow)2 else 0));e.long(k.ttlMax);e.text(k.policy.take(128))
        e.finish()
    }

    /** [chat]'s kept line; its version is the later of its record's and the journal's (a stale line's version moves in the
     * journal alone, without writing the record again). A chat the ring does not name counts as at least the newest version
     * that left it (review 2026-11-23: it may have been moved there after its record was written, so a version read before
     * never matches again). 2026-11-24 (emulator, 383 chats: the list put back one fold a pass, every other refused): that
     * bound was the ring's oldest entry, which the list's own puts moved on - only real changes move [Journal.evicted]. */
    fun kept(chat:String):Kept? {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return null
        val raw=records.get(lineKey(g,chat)) ?: return null
        val k=try { decode(raw) } finally { raw.fill(0) }
        val j=journal()
        val moved=j.recent.lastOrNull { it.first==chat }?.second ?: j.evicted
        return if(moved>k.version)Kept(k.line,moved,k.seen,k.cleared,k.pending,k.volatile,k.ttlMax,k.overflow,k.policy) else k
    }
    /** [chat]'s version moved in the journal only (its record stays as it is): a stale line that is stale still. */
    private fun bump(chat:String) {
        val j=journal();val version=j.version+1
        journal=named(j,chat,version);changed.add(chat)
    }
    /** [j] with [chat] changed at [version]: named last in the ring; what leaves the ring moves [Journal.evicted]. */
    private fun named(j:Journal,chat:String,version:Long):Journal {
        val all=j.recent.filter { it.first!=chat && it.first.isNotEmpty() }+(chat to version)
        val left=all.size-RECENT_MAX
        return Journal(version,if(left>0)all.drop(left) else all,if(left>0)maxOf(j.evicted,all[left-1].second) else j.evicted)
    }
    fun journal():Journal {
        journal?.let { return it }
        val g=generation() ?: return Journal(0L,emptyList())
        val raw=records.get(journalKey(g)) ?: return Journal(0L,emptyList()).also { journal=it }
        return try {
            val d=VaultFormat.Decoder(raw);val format=d.int();demand(format==FORMAT || format==JOURNAL_FORMAT,VaultError.CORRUPT)
            val version=d.long();val n=d.int();demand(version>=0L && n in 0..RECENT_READ,VaultError.CORRUPT)
            val recent=ArrayList<Pair<String,Long>>()
            repeat(n) { recent.add(d.text(300).also { demand(CHAT.matches(it),VaultError.CORRUPT) } to d.long()) }
            val kept=recent.takeLast(RECENT_MAX)
            // FORMAT (before 2026-11-24) kept no bound: a full ring's entries are its newest, everything older may have left it.
            val evicted=if(format==JOURNAL_FORMAT)d.long() else if(recent.size>=RECENT_MAX)kept.first().second-1 else 0L
            // A later build's longer ring read in part: what is not read counts as left.
            val bound=if(recent.size>kept.size)maxOf(evicted,recent[recent.size-kept.size-1].second) else evicted
            d.end();demand(bound in 0L..version,VaultError.CORRUPT);Journal(version,kept,bound)
        } catch(_:VaultException) {
            // Review 2026-11-23: a journal this build cannot read (another format) must not freeze every line. A new one
            // starts past any version a counter could have reached (microseconds now), so no old version matches again;
            // naming no chat, it has the list read every line (everything before it counts as left the ring).
            val v=System.currentTimeMillis()*1000L
            Journal(v,emptyList(),v).also { changed.add("") }
        } finally { raw.fill(0) }.also { journal=it }
    }
    /** [chat]'s line written as [k] (its version taken from the journal, which names the chat). [named] false: the list's own
     * fold put back - the version moves, the ring is left as it is (the list knows the line it put; naming it pushed the
     * other chats out, and every later put of the same pass was refused, 2026-11-24). */
    private fun write(g:String,chat:String,k:Kept,named:Boolean=true):Long {
        val j=journal();val version=j.version+1
        val raw=encode(Kept(k.line,version,k.seen,k.cleared,k.pending.filterTo(LinkedHashSet()) { ID.matches(it) },k.volatile,k.ttlMax,k.overflow,k.policy))
        try { records.put(lineKey(g,chat),raw) } finally { raw.fill(0) }
        journal=if(named)named(j,chat,version) else Journal(version,j.recent,j.evicted)
        changed.add(chat);return version
    }

    /** [row] was stored in [chat] ([peer]: a direct chat's other side, null for a group; [me]: this account; [stored]: whether
     * a message id is in the vault already): its line moves on, or becomes stale; a chat with no line yet gets a stale one,
     * so the list folds it. Only a message not stored yet is waited on (review 2026-11-23: ordinary edits filled the list). */
    fun stored(chat:String,row:NativeRow,me:String,peer:String?,stored:(String)->Boolean) {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return
        val k=kept(chat)
        val before=k?.pending ?: emptySet()
        val step=if(k?.overflow==true)ChatLines.Step(null,before) else ChatLines.step(k?.line,k?.seen ?: 0L,k?.cleared ?: 0L,before,row,me,peer)
        val pending=step.pending.filterTo(LinkedHashSet()) { it in before || !stored(it) }
        val overflow=(k?.overflow ?: false) || pending.size>ChatLines.PENDING_MAX
        val ttlMax=maxOf(k?.ttlMax ?: 0L,if(row.kind=="ttl")row.ttl ?: 0L else 0L,step.line?.ttl ?: 0L)
        // A fresh line nothing changed stays as it is; a stale one moves its version with every row (review 2026-11-23:
        // the list's fold of a stale line must not be kept over a message stored while it read the tail).
        if(k!=null && k.line!=null && step.line===k.line && pending==k.pending && ttlMax==k.ttlMax)return
        // Stale it was and stale it stays, nothing else kept changed: only its version moves (review 2026-11-23's race).
        if(k!=null && k.line==null && step.line==null && !overflow && pending==k.pending && ttlMax==k.ttlMax) { bump(chat);return }
        write(g,chat,Kept(if(overflow)null else step.line,0L,k?.seen ?: 0L,k?.cleared ?: 0L,
            if(overflow)pending.toList().takeLast(ChatLines.PENDING_MAX).toSet() else pending,
            (k?.volatile ?: false) || ttlMax>0L,ttlMax,overflow,k?.policy ?: ""))
    }
    /** [chat]'s line is stale whatever is kept now (its record could not be read): written without reading it. */
    fun reset(chat:String) {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return
        write(g,chat,Kept(null,0L,0L,0L,emptySet()))
    }
    /** Something [chat]'s line may show changed in a way only a fold can tell: it is stale (its version moves even when it was
     * stale already, so a fold read before this is not kept). */
    fun stale(chat:String) {
        demand(CHAT.matches(chat),VaultError.INVALID)
        val g=generation() ?: return
        val k=kept(chat)
        if(k!=null && k.line==null) { bump(chat);return }
        write(g,chat,Kept(null,0L,k?.seen ?: 0L,k?.cleared ?: 0L,k?.pending ?: emptySet(),k?.volatile ?: false,k?.ttlMax ?: 0L,k?.overflow ?: false,k?.policy ?: ""))
    }
    /** The list's fold of [chat] with the marks it used ([volatile]: its tail had invitation cards, whose showing hangs on
     * settings): kept only when the line is still at [expected] (nothing changed it since the list read it); the new
     * version, or null when it was not kept. */
    fun put(chat:String,line:ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean=false,policy:String=""):Long? {
        demand(CHAT.matches(chat) && seen>=0L && cleared>=0L,VaultError.INVALID)
        val g=generation() ?: throw VaultException(VaultError.UNAVAILABLE)
        // A record this build cannot read (another format, damage) was read as none: the fold replaces it.
        val k=try { kept(chat) } catch(_:VaultException) { null }
        if((k?.version ?: 0L)!=expected)return null
        val ttlMax=maxOf(k?.ttlMax ?: 0L,line.ttl)
        return write(g,chat,Kept(line,0L,seen,cleared,k?.pending ?: emptySet(),volatile || ttlMax>0L,ttlMax,k?.overflow ?: false,policy),named=false)
    }
    /** The journal of this transaction's changes, written once at its end. */
    /** [batchEnd]: the batch's own end - inside a batch only that writes the journal. */
    fun flush(batchEnd:Boolean=false) {
        if(shared!=null && !batchEnd)return
        if(changed.isEmpty() || changed.all { it.isEmpty() } && journal==null)return
        val g=generation() ?: return
        val j=journal ?: return
        val raw=VaultFormat.Encoder().use { e ->
            e.int(JOURNAL_FORMAT);e.long(j.version);e.int(j.recent.size);j.recent.forEach { (chat,v) -> e.text(chat);e.long(v) };e.long(j.evicted);e.finish()
        }
        try { records.put(journalKey(g),raw) } finally { raw.fill(0) }
        changed.clear()
    }
}
