package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ChatSummary against the rules of public/js/native-chat-summary.js. */
class ChatSummaryTest {
    private val texts=FoldTexts("NEW","UNREADABLE","INVITE",{ _,o,_ -> "call:$o" },{ a,v -> "gift:$a:$v" })
    private fun t(id:String,from:String,ts:Long,text:String="x")=NativeRow("$from:$id",from,ts,0,"text",text=text)
    private fun direct(vararg rows:NativeRow,seen:Long=0,cleared:Long=0,limit:Int=50)=ChatSummary.direct(rows.toList(),"p","me",seen,cleared,texts,limit)

    @Test fun countsThePeersMessagesAfterSeen() = assertEquals(2,direct(t("1","p",10),t("2","p",20),t("3","p",30),seen=10).unread)
    @Test fun writingMeansWhatCameBeforeWasSeen() = assertEquals(1,direct(t("1","p",10),t("2","me",20),t("3","p",30)).unread)
    @Test fun aCallIsNotWritingAndOnlyAMissedOneCounts() {
        val missed=NativeRow("p:c","p",20,0,"call",callId="c",outcome="cancelled")
        val made=NativeRow("me:c2","me",25,0,"call",callId="d",outcome="answered",durationMs=1000)
        assertEquals(3,direct(t("1","p",10),missed,made,t("3","p",30)).unread)
    }
    @Test fun clearedHidesAndTheReadMarkerCounts() {
        val r=direct(t("1","p",10),t("2","p",20),NativeRow("me:r","me",25,0,"read",upTo=20),t("3","p",30),cleared=5)
        assertEquals(1,r.unread);assertEquals("p:3",r.last?.id)
    }
    @Test fun theLastIsNotDeleted() {
        val r=direct(t("1","p",10,"keep"),t("2","p",20,"gone"),NativeRow("p:2","p",21,1,"deleted"))
        assertEquals("keep",r.last?.text)
    }
    @Test fun moreWhenTheWholeFullTailIsUnread() {
        assertTrue(direct(t("1","p",10),t("2","p",20),limit=2).more)
        assertFalse(direct(t("1","me",10),t("2","p",20),limit=2).more)
    }
    @Test fun groupMentions() {
        val tagged=NativeRow("a:1","a",10,0,"text",text="hi @me",mentions=listOf("me"))
        val r=ChatSummary.group(listOf(tagged,t("2","b",20)),"me",0,0,texts,50)
        assertEquals(2,r.unread);assertTrue(r.mentioned)
    }
    @Test fun previews() {
        fun pv(m:FoldedMessage,group:Boolean=false)=ChatSummary.preview(m,"me",group,"Вы: ",{ "Аня" },{ "Фото" },"Удалено")
        assertEquals("Вы: hello",pv(FoldedMessage("me:1","me",1,0,"hello")))
        assertEquals("Аня: a b",pv(FoldedMessage("a:1","a",1,0,"a\nb"),group=true))
        assertEquals("Фото: look",pv(FoldedMessage("a:1","a",1,0,"look",mediaKind="photo")))
        assertEquals("Удалено",pv(FoldedMessage("a:1","a",1,0,null,deleted=true)))
        assertEquals("я".repeat(60)+"…",pv(FoldedMessage("a:1","a",1,0,"я".repeat(80)))) // UI audit 2026-10-31: ends in «…»
    }
    // Review 2026-10-25: a message hidden for me leaves the line; a group's kept decision decides its removals.
    @Test fun aHiddenMessageLeavesTheLine() {
        val line=ChatSummary.direct(listOf(t("1","p",10,"old"),t("2","p",20,"gone")),"p","me",0,0,texts,50,hidden=setOf("p:2"))
        assertEquals("old",line.last?.text);assertEquals(1,line.unread)
    }
    @Test fun aGroupLineFollowsTheKeptDecisions() {
        val rows=listOf(t("1","a",10,"hi"),NativeRow("c:r","c",20,0,"remove",targetAuthor="a",targetLogicalId="1"))
        assertEquals("hi",ChatSummary.group(rows,"me",0,0,texts,50).last?.text)
        assertEquals(null,ChatSummary.group(rows,"me",0,0,texts,50,kept=mapOf("c:r" to true)).last)
        assertEquals(null,ChatSummary.group(rows,"me",0,0,texts,50,moderators=setOf("c")).last)
    }
}
