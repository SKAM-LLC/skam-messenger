package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

/** ChatLines: a line folded with no language, kept and read back, then said
 * in the list's words is the line ChatSummary makes from the same rows - for any mix of rows, marks and choices. */
class ChatLinesTest {
    private val texts=FoldTexts("NEW","UNREADABLE","INVITE",{ d,o,s -> "call:$d:$o:$s" },{ a,v -> "gift:$a:$v" },
        cleared="CLEARED",ttl={ _,_ -> "" })

    private fun clip(s:String?)=s?.let { val c=it.codePoints().limit(ChatLines.TEXT_MAX.toLong()).toArray();String(c,0,c.size) }
    private fun shape(l:ChatSummary.Line)=listOf(l.unread,l.mentioned,l.more,l.nothing,l.last?.let { m ->
        listOf(m.id,m.sender,m.ts,clip(m.text),m.notice,m.mediaKind,m.mediaId!=null,m.editedAt,m.mentions,m.isCall,m.callDirection,
            m.callOutcome,m.callSeconds,m.isGift,m.isInvite) })
    private fun kept(l:ChatSummary.Line)=ChatLines.localize(ChatLines.decode(ChatLines.encode(l))!!,texts)

    /** Rows of a chat between [people], in a random order of kinds, ids reused for edits, removals and reactions. */
    private fun rows(r:Random,people:List<String>,n:Int,group:Boolean):List<NativeRow> {
        val out=ArrayList<NativeRow>();val made=ArrayList<NativeRow>();var ts=1_000L
        repeat(n) { i ->
            ts+=if(r.nextInt(8)==0)-r.nextInt(500).toLong() else r.nextInt(3_000_000).toLong()
            val who=people[r.nextInt(people.size)];val id="$who:m$i"
            val row=when(r.nextInt(20)) {
                0 -> NativeRow(id,who,ts,0,"media",caption=if(r.nextBoolean())"cap $i" else null,mediaKind=listOf("photo","voice","file")[r.nextInt(3)],mediaId="x$i")
                1 -> NativeRow(id,who,ts,0,"call",callId="c${r.nextInt(5)}",outcome=listOf("answered","missed","cancelled","declined")[r.nextInt(4)],durationMs=r.nextInt(600_000).toLong())
                2 -> NativeRow(id,who,ts,0,"gift",giftAsset="USDT",giftAmount="${r.nextInt(100)}")
                3 -> NativeRow(id,who,ts,0,"unreadable")
                4 -> NativeRow(id,who,ts,0,"group-invite",inviteGroup=r.nextInt(9).toLong(),inviteId="inv$i")
                5 -> NativeRow(id,who,ts,0,"future-kind")
                6 -> made.randomOf(r)?.let { NativeRow(it.id,it.sender,ts,1L+r.nextInt(3),"text",text="edit $i") }
                7 -> made.randomOf(r)?.let { NativeRow(it.id,it.sender,ts,1L+r.nextInt(3),"deleted") }
                8 -> made.randomOf(r)?.let { NativeRow("$who:rm$i",who,ts,0,"remove",targetAuthor=it.sender,targetLogicalId=it.id.substringAfter(':')) }
                9 -> made.randomOf(r)?.let { NativeRow("$who:re$i",who,ts,0,"reaction",targetAuthor=it.sender,targetLogicalId=it.id.substringAfter(':'),emoji="+") }
                10 -> NativeRow("$who:rd$i",who,ts,0,"read",upTo=ts-r.nextInt(5_000_000))
                11 -> if(group)NativeRow("$who:cl$i",who,ts,0,"clear",before=ts) else null
                12 -> NativeRow("$who:tt$i",who,ts,0,"ttl",ttl=listOf(0L,60L,86_400L)[r.nextInt(3)])
                13 -> made.randomOf(r)?.let { NativeRow("$who:pn$i",who,ts,0,"pin",targetAuthor=it.sender,targetLogicalId=it.id.substringAfter(':'),pinned=r.nextBoolean()) }
                14 -> made.randomOf(r)?.let { NativeRow(it.id,it.sender,ts,1L+r.nextInt(3),"media",mediaKind="photo") }
                // An edit or a tombstone that comes before its message (the network keeps no order).
                15 -> people[r.nextInt(people.size)].let { a -> NativeRow("$a:m${i+1+r.nextInt(6)}",a,ts,1L+r.nextInt(2),if(r.nextBoolean())"deleted" else "text",text="early $i") }
                else -> NativeRow(id,who,ts,0,"text",text="hi $i "+"ж".repeat(r.nextInt(260)),
                    mentions=if(group && r.nextInt(4)==0)listOf(people[r.nextInt(people.size)]) else null)
            } ?: NativeRow(id,who,ts,0,"text",text="t$i")
            out.add(row);if(row.revision==0L && row.kind in setOf("text","media","call","gift","unreadable","group-invite","future-kind"))made.add(row)
        }
        return out
    }
    private fun <T> List<T>.randomOf(r:Random):T? = if(isEmpty())null else this[r.nextInt(size)]

    @Test fun aKeptDirectLineIsTheLineTheListReads() {
        val r=Random(20261123)
        repeat(600) { case ->
            val rows=rows(r,listOf("p","me"),1+r.nextInt(70),group=false)
            val ids=rows.map { it.id }.distinct()
            val hidden=ids.filter { r.nextInt(10)==0 }.toSet()
            val seen=if(r.nextBoolean())0L else rows[r.nextInt(rows.size)].ts
            val cleared=if(r.nextInt(5)==0)rows[r.nextInt(rows.size)].ts else 0L
            val limit=if(r.nextBoolean())50 else rows.size
            val refuse=r.nextInt(3)==0
            val accepts={ s:String,k:String -> !(refuse && s=="p" && k=="voice") }
            val read=ChatSummary.direct(rows,"p","me",seen,cleared,texts,limit,accepts,hidden)
            val line=ChatLines.direct(rows,"p","me",seen,cleared,limit,accepts,hidden)
            assertEquals("case $case",shape(read),shape(kept(line)))
        }
    }
    @Test fun aKeptGroupLineIsTheLineTheListReads() {
        val r=Random(11232026)
        repeat(600) { case ->
            val people=listOf("me","a","b","c")
            val rows=rows(r,people,1+r.nextInt(70),group=true)
            val ids=rows.map { it.id }.distinct()
            val hidden=ids.filter { r.nextInt(10)==0 }.toSet()
            val moderators=people.filter { r.nextBoolean() }.toSet()
            val decisions=ids.filter { r.nextInt(6)==0 }.associateWith { r.nextBoolean() }
            val seen=if(r.nextBoolean())0L else rows[r.nextInt(rows.size)].ts
            val cleared=if(r.nextInt(5)==0)rows[r.nextInt(rows.size)].ts else 0L
            val limit=if(r.nextBoolean())50 else rows.size
            val read=ChatSummary.group(rows,"me",seen,cleared,texts,limit,moderators,hidden,decisions)
            val line=ChatLines.group(rows,"me",seen,cleared,limit,moderators,hidden,decisions)
            assertEquals("case $case",shape(read),shape(kept(line)))
        }
    }
    /** A line kept over the start of a history and moved on row by row (folded again
     * wherever the step asks) is the whole history's line - for direct chats and groups, rows in any order. */
    @Test fun aLineMovedOnRowByRowIsTheWholeHistorysLine() {
        val r=Random(23112026);var folds=0;var steps=0
        repeat(1500) { case ->
            val group=r.nextBoolean()
            val people=if(group)listOf("me","a","b") else listOf("p","me")
            val rows=rows(r,people,2+r.nextInt(80),group)
            val seen=if(r.nextBoolean())0L else rows[r.nextInt(rows.size)].ts
            val cleared=if(r.nextInt(5)==0)rows[r.nextInt(rows.size)].ts else 0L
            val moderators=people.filter { r.nextBoolean() }.toSet()
            fun whole(n:Int)=if(group)ChatLines.group(rows.take(n),"me",seen,cleared,Int.MAX_VALUE,moderators)
                else ChatLines.direct(rows.take(n),"p","me",seen,cleared,Int.MAX_VALUE)
            val start=r.nextInt(rows.size)
            var line:ChatSummary.Line?=whole(start);var pending=emptySet<String>()
            for(i in start until rows.size) {
                val s=ChatLines.step(line,seen,cleared,pending,rows[i],"me",if(group)null else "p")
                pending=s.pending;steps++
                line=s.line ?: whole(i+1).also { folds++ }
            }
            assertEquals("case $case",shape(whole(rows.size)),shape(line!!))
        }
        assertEquals(true,steps>0)
    }
    /** Everyday traffic (texts and media both ways, now and then a reaction, an edit or a read marker) moves the line on by
     * itself: a fold for fewer than one row in ten - the point of keeping it. */
    @Test fun everydayTrafficRarelyFoldsAgain() {
        val r=Random(42);var folds=0;var steps=0
        repeat(200) {
            val rows=ArrayList<NativeRow>();var ts=1_000L
            repeat(300) { i -> ts+=1+r.nextInt(60_000)
                val who=if(r.nextBoolean())"p" else "me"
                rows.add(when(r.nextInt(40)) {
                    0 -> NativeRow("$who:re$i",who,ts,0,"reaction",targetAuthor="p",targetLogicalId="m${maxOf(0,i-1)}",emoji="+")
                    1 -> NativeRow("$who:rd$i",who,ts,0,"read",upTo=ts)
                    2 -> rows.lastOrNull { it.kind=="text" && it.sender==who }?.let { NativeRow(it.id,who,ts,1,"text",text="fixed") }
                        ?: NativeRow("$who:m$i",who,ts,0,"text",text="t$i")
                    3,4 -> NativeRow("$who:m$i",who,ts,0,"media",mediaKind="photo",mediaId="x$i")
                    else -> NativeRow("$who:m$i",who,ts,0,"text",text="t$i")
                }) }
            var line:ChatSummary.Line?=ChatLines.direct(emptyList(),"p","me",0,0,Int.MAX_VALUE);var pending=emptySet<String>()
            for(i in rows.indices) {
                val s=ChatLines.step(line,0,0,pending,rows[i],"me","p");pending=s.pending;steps++
                line=s.line ?: ChatLines.direct(rows.take(i+1),"p","me",0,0,Int.MAX_VALUE).also { folds++ }
            }
            assertEquals(ChatLines.direct(rows,"p","me",0,0,Int.MAX_VALUE).unread,line!!.unread)
        }
        assertEquals("folds $folds of $steps",true,folds*10<steps)
    }
    @Test fun aKeptLineHoldsNoWords() {
        val call=NativeRow("p:c","p",10,0,"call",callId="c",outcome="missed")
        val bytes=ChatLines.encode(ChatLines.direct(listOf(call),"p","me",0,0,50))
        val json=String(bytes,Charsets.UTF_8)
        assertEquals(false,json.contains("\\u0000") || json.contains("\u0000"))
        assertEquals("call:in:missed:null",kept(ChatLines.direct(listOf(call),"p","me",0,0,50)).last?.text)
    }
    @Test fun anotherVersionOrBrokenBytesReadAgain() {
        assertNull(ChatLines.decode("""{"v":99,"u":0}""".toByteArray()))
        assertNull("lines of version 1 (no pictures) are read again",ChatLines.decode("""{"v":1,"u":0}""".toByteArray()))
        assertNull(ChatLines.decode("nonsense".toByteArray()))
        assertNull(ChatLines.decode("""{"v":2,"u":-1}""".toByteArray()))
        assertNull(ChatLines.decode("""{"v":2,"u":0,"last":{"id":"a","s":"b","ts":1,"k":"weird"}}""".toByteArray()))
    }
    /** A kept line keeps its message's blurred preview, not an oversized one. */
    @Test fun aKeptLineKeepsItsPicture() {
        val m=FoldedMessage(id="p",sender="peer",ts=5L,revision=0L,text=null,mediaKind="photo",mediaId="x",mediaThumb="QUJD")
        assertEquals("QUJD",ChatLines.decode(ChatLines.encode(ChatSummary.Line(m,1,false,false)))!!.last!!.mediaThumb)
        val big=m.copy(mediaThumb="A".repeat(ListLinesCodec.THUMB_CHARS+1))
        assertNull(ChatLines.decode(ChatLines.encode(ChatSummary.Line(big,1,false,false)))!!.last!!.mediaThumb)
    }
}
