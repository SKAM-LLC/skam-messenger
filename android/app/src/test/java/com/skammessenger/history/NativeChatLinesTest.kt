package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.chats.ChatLines
import com.skammessenger.chats.NativeRow

/** Each chat's list line kept in the vault - moved on by an ordinary message, stale for anything
 * only a fold can tell, put back by the list only over the version it read, and named in a journal of changed chats. */
class NativeChatLinesTest {
    private class Records(anchorId:String?="a".repeat(64)) {
        val rows=LinkedHashMap<String,ByteArray>();var puts=0
        private fun name(k:DmStateKey)=k.family.tag.toString()+"/"+k.fields.joinToString("/")
        val records:DmStateRecords=java.lang.reflect.Proxy.newProxyInstance(DmStateRecords::class.java.classLoader,arrayOf(DmStateRecords::class.java)) { _,method,args ->
            when(method.name) {
                "get"->{val k=args[0] as DmStateKey;rows[name(k)]?.let { DmStateCodec.payload(it,k) }}
                "has"->rows.containsKey(name(args[0] as DmStateKey))
                "put"->{val k=args[0] as DmStateKey;puts++;rows[name(k)]=DmStateCodec.record(k,(args[1] as ByteArray).copyOf());Unit}
                "delete"->{rows.remove(name(args[0] as DmStateKey));Unit}
                else->throw UnsupportedOperationException(method.name)
            }
        } as DmStateRecords
        init {
            if(anchorId!=null) {
                records.put(DmStateKey(DmStateFamily.ANCHOR),DmStateCodec.anchor(OlmAnchor(anchorId,ByteArray(32){1},ByteArray(32){2})))
                records.put(DmStateKey(DmStateFamily.ACCOUNT),byteArrayOf(9))
            }
            puts=0
        }
    }
    private val me="C".repeat(42)+"A";private val peer="B".repeat(42)+"A";private val chat="dm:$peer"
    private fun lid(n:Int)=("L$n").padEnd(21,'x')+"A"
    private fun text(n:Int,from:String,ts:Long)=NativeRow("$from:${lid(n)}",from,ts,0,"text",text="t$n")
    /** A fresh transaction's view (each Tx makes its own NativeChatLines). */
    private fun tx(r:Records)=NativeChatLines(r.records)
    private fun fold(vararg rows:NativeRow)=ChatLines.direct(rows.toList(),peer,me,0,0,Int.MAX_VALUE)

    @Test fun aChatWithNoLineGetsAStaleOneForTheListToFold() {
        val r=Records()
        tx(r).apply { stored(chat,text(1,peer,10),me,peer) { false };flush() }
        val k=tx(r).kept(chat)!!
        assertNull(k.line);assertTrue(k.version>0)
        assertEquals(listOf(chat to k.version),tx(r).journal().recent)
    }
    @Test fun anOrdinaryMessageMovesTheLineOnAndTheJournalNamesIt() {
        val r=Records()
        val put=tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L).also { flush() } }!!
        tx(r).apply { stored(chat,text(2,peer,20),me,peer) { false };flush() }
        val k=tx(r).kept(chat)!!
        assertEquals(2,k.line!!.unread);assertEquals("$peer:${lid(2)}",k.line!!.last!!.id);assertTrue(k.version>put)
        assertEquals(k.version,tx(r).journal().version)
        tx(r).apply { stored(chat,text(3,me,30),me,peer) { false };flush() }
        assertEquals(0,tx(r).kept(chat)!!.line!!.unread)
    }
    @Test fun aReactionWritesNothing() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L);flush() }
        val before=r.puts
        tx(r).apply { stored(chat,NativeRow("$me:${lid(9)}",me,20,0,"reaction",targetAuthor=peer,targetLogicalId=lid(1),emoji="+"),me,peer) { false };flush() }
        assertEquals(before,r.puts)
    }
    @Test fun anEditMakesItStaleAndAnEarlyEditWaitsForItsMessage() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L);flush() }
        tx(r).apply { stored(chat,NativeRow("$peer:${lid(5)}",peer,20,1,"text",text="early"),me,peer) { false };flush() }
        val stale=tx(r).kept(chat)!!;assertNull(stale.line);assertTrue("$peer:${lid(5)}" in stale.pending)
        // The list folds it again and puts it back; then the edited message itself arrives: folded again.
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,stale.version);flush() }
        tx(r).apply { stored(chat,text(5,peer,30),me,peer) { false };flush() }
        val k=tx(r).kept(chat)!!;assertNull(k.line);assertFalse("$peer:${lid(5)}" in k.pending)
    }
    /** Review 2026-11-23: an edit of a message already kept waits on nothing; a stale line's version moves with every row and
     * every staleness, so a fold read before them is not kept; too many waiting ids fold the chat for good. */
    @Test fun onlyMissingMessagesWaitAndAStaleLineStillMoves() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L);flush() }
        tx(r).apply { stored(chat,NativeRow("$peer:${lid(1)}",peer,20,1,"text",text="fixed"),me,peer) { true };flush() }
        val k=tx(r).kept(chat)!!;assertNull(k.line);assertTrue(k.pending.isEmpty())
        tx(r).apply { stored(chat,text(2,peer,30),me,peer) { true };flush() }
        val moved=tx(r).kept(chat)!!;assertNull(moved.line);assertTrue(moved.version>k.version)
        assertNull(tx(r).run { put(chat,fold(text(1,peer,10)),0,0,k.version) })
        tx(r).apply { stale(chat);flush() };assertTrue(tx(r).kept(chat)!!.version>moved.version)
    }
    @Test fun tooManyWaitingIdsFoldTheChatForGood() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L);flush() }
        val t=tx(r)
        repeat(ChatLines.PENDING_MAX+1) { i -> t.stored(chat,NativeRow("$peer:${lid(100+i)}",peer,20L+i,1,"deleted"),me,peer) { false } }
        t.flush()
        val k=tx(r).kept(chat)!!;assertTrue(k.overflow);assertEquals(ChatLines.PENDING_MAX,k.pending.size)
        val v=tx(r).run { put(chat,fold(text(1,peer,10)),0,0,k.version).also { flush() } }!!
        tx(r).apply { stored(chat,text(3,peer,99),me,peer) { true };flush() }
        assertNull(tx(r).kept(chat)!!.line);assertTrue(tx(r).kept(chat)!!.version>v)
    }
    @Test fun anUnreadableJournalIsReplacedNotFrozen() {
        val r=Records()
        tx(r).apply { stale(chat);flush() }
        val key=r.rows.keys.first { it.startsWith(DmStateFamily.CHAT_LINES_JOURNAL.tag.toString()+"/") }
        r.records.put(DmStateKey(DmStateFamily.CHAT_LINES_JOURNAL,key.substringAfter('/').split('/')),byteArrayOf(7,7,7))
        tx(r).apply { stale(chat);flush() }
        val j=tx(r).journal();assertTrue(j.version>1_000_000_000L);assertEquals(chat,j.recent.last().first)
    }
    @Test fun autoDeleteMakesALineVolatile() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L);flush() }
        tx(r).apply { stored(chat,NativeRow("$peer:${lid(7)}",peer,20,0,"ttl",ttl=86_400L),me,peer) { true };flush() }
        val k=tx(r).kept(chat)!!;assertTrue(k.volatile);assertEquals(86_400L,k.ttlMax)
    }
    @Test fun theListsFoldIsKeptOnlyOverTheVersionItRead() {
        val r=Records()
        val v=tx(r).run { put(chat,fold(text(1,peer,10)),0,0,0L).also { flush() } }!!
        tx(r).apply { stored(chat,text(2,peer,20),me,peer) { false };flush() }
        assertNull(tx(r).run { put(chat,fold(text(1,peer,10)),0,0,v) })
        assertEquals(2,tx(r).kept(chat)!!.line!!.unread)
    }
    @Test fun staleAndResetAndNoAccountYet() {
        val r=Records()
        tx(r).run { put(chat,fold(text(1,peer,10)),5,0,0L);flush() }
        tx(r).apply { stale(chat);flush() }
        assertNull(tx(r).kept(chat)!!.line);assertEquals(5L,tx(r).kept(chat)!!.seen)
        tx(r).apply { reset(chat);flush() };assertEquals(0L,tx(r).kept(chat)!!.seen)
        val none=Records(anchorId=null)
        tx(none).apply { stored(chat,text(1,peer,10),me,peer) { false };stale(chat);flush() }
        assertEquals(0,none.puts);assertNull(tx(none).kept(chat))
    }
    @Test fun theJournalKeepsTheLatestChatsOnly() {
        val r=Records()
        val t=tx(r)
        repeat(NativeChatLines.RECENT_MAX+10) { i -> t.stale("dm:"+("D$i").padEnd(42,'x')+"A") }
        t.flush()
        val j=tx(r).journal()
        assertEquals(NativeChatLines.RECENT_MAX,j.recent.size);assertEquals(j.version,j.recent.last().second)
        assertEquals((NativeChatLines.RECENT_MAX+10).toLong(),j.version)
    }
    private fun dm(i:Int)="dm:"+("D$i").padEnd(42,'x')+"A"
    /** 2026-11-24 (emulator, 383 chats: the list kept one fold a pass, every other refused): the list's puts name no chat, so
     * with a full ring the chats outside it keep the version each was read at, and every put of a pass is kept. */
    @Test fun theListsPutsLeaveTheRingAndEveryOtherReadAsItWas() {
        val r=Records()
        val t=tx(r);repeat(NativeChatLines.RECENT_MAX+5) { i -> t.stale(dm(i)) };t.flush()
        val out=(0 until 5).map { dm(it) }
        val ring=tx(r).journal().recent
        assertTrue(out.all { c -> ring.none { it.first==c } })
        val read=out.associateWith { tx(r).kept(it)!!.version }
        val p=tx(r)
        for(c in out) assertNotNull(c,p.put(c,fold(text(1,peer,10)),0,0,read.getValue(c)))
        p.flush()
        assertEquals(ring,tx(r).journal().recent)
        assertEquals((NativeChatLines.RECENT_MAX+10).toLong(),tx(r).journal().version)
        assertTrue(out.all { tx(r).kept(it)!!.line!=null })
    }
    /** Review 2026-11-23's guard holds: a stale line that moved on in the journal alone and then left the ring is never matched
     * by a fold read before it moved; read after it moved, it is. */
    @Test fun aChatThatLeftTheRingIsNotMatchedByAReadBeforeItMoved() {
        val r=Records()
        tx(r).apply { stale(chat);flush() }
        val before=tx(r).kept(chat)!!.version
        tx(r).apply { stale(chat);flush() }
        val after=tx(r).kept(chat)!!.version;assertTrue(after>before)
        val t=tx(r);repeat(NativeChatLines.RECENT_MAX) { i -> t.stale(dm(i)) };t.flush()
        assertTrue(tx(r).journal().recent.none { it.first==chat });assertEquals(after,tx(r).journal().evicted)
        assertNull(tx(r).run { put(chat,fold(text(1,peer,10)),0,0,before) })
        assertNotNull(tx(r).run { put(chat,fold(text(1,peer,10)),0,0,after).also { flush() } })
    }
    /** A journal written before 2026-11-24 (format 3, no bound) is read: a full ring's older chats count as left it. */
    @Test fun anOlderJournalIsRead() {
        val r=Records()
        tx(r).apply { stale(chat);flush() }
        val key=r.rows.keys.first { it.startsWith(DmStateFamily.CHAT_LINES_JOURNAL.tag.toString()+"/") }
        val dk=DmStateKey(DmStateFamily.CHAT_LINES_JOURNAL,key.substringAfter('/').split('/'))
        fun old(n:Int)=VaultFormat.Encoder().use { e -> e.int(3);e.long(100L);e.int(n);repeat(n) { i -> e.text(dm(i));e.long(37L+i) };e.finish() }
        r.records.put(dk,old(2))
        tx(r).journal().let { assertEquals(100L,it.version);assertEquals(2,it.recent.size);assertEquals(0L,it.evicted) }
        r.records.put(dk,old(NativeChatLines.RECENT_MAX))
        tx(r).journal().let { assertEquals(NativeChatLines.RECENT_MAX,it.recent.size);assertEquals(36L,it.evicted) }
        tx(r).apply { stale(chat);flush() }
        tx(r).journal().let { assertEquals(101L,it.version);assertEquals(37L,it.evicted);assertEquals(chat,it.recent.last().first) }
    }
    @Test fun aLongTextLineFitsAVaultRecord() {
        val r=Records()
        val long=NativeRow("$peer:${lid(1)}",peer,10,0,"text",text="ж".repeat(5000),mentions=List(64) { me })
        assertNotNull(tx(r).run { put(chat,fold(long),0,0,0L).also { flush() } })
        assertEquals(ChatLines.TEXT_MAX,tx(r).kept(chat)!!.line!!.last!!.text!!.codePointCount(0,tx(r).kept(chat)!!.line!!.last!!.text!!.length))
    }
    @Test fun aBadChatNameIsRefused() {
        try { tx(Records()).stale("dm:short");fail("accepted") } catch(_:VaultException) {}
    }
}
