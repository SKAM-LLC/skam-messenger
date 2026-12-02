package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NativeRowFold against the rules of public/js/native-text-fold.js foldNativeRows. */
class NativeRowFoldTest {
    private val texts=FoldTexts("NEW","UNREADABLE","INVITE",{ d,o,s -> "call:$d:$o:${s ?: "-"}" },{ a,v -> "gift:$a:$v" })
    private fun text(id:String,from:String,ts:Long,text:String,rev:Long=0)=NativeRow("$from:$id",from,ts,rev,"text",text=text)
    private fun fold(vararg rows:NativeRow,me:String="me")=NativeRowFold.fold(rows.toList(),texts,me)

    @Test fun editsInsideTheWindowReplaceTheText() {
        val r=fold(text("1","a",1000,"hi"),text("1","a",2000,"hello",rev=1))
        assertEquals("hello",r.messages.single().text);assertEquals(2000L,r.messages.single().editedAt);assertEquals(1L,r.messages.single().revision)
    }
    @Test fun anEditAfterTwoHoursIsIgnoredButCountsTheRevision() {
        val r=fold(text("1","a",0,"hi"),text("1","a",NativeRowFold.EDIT_WINDOW_MS+1,"late",rev=1))
        assertEquals("hi",r.messages.single().text);assertNull(r.messages.single().editedAt);assertEquals(1L,r.messages.single().revision)
    }
    @Test fun anEditBeforeTheOriginalIsIgnored() = assertEquals("hi",fold(text("1","a",5000,"hi"),text("1","a",4000,"x",rev=1)).messages.single().text)
    @Test fun theHighestRevisionWinsThenTheLaterThenTheLargerText() {
        assertEquals("b",fold(text("1","a",0,"o"),text("1","a",30,"b",rev=2),text("1","a",40,"a",rev=1)).messages.single().text)
        assertEquals("y",fold(text("1","a",0,"o"),text("1","a",30,"x",rev=1),text("1","a",30,"y",rev=1)).messages.single().text)
    }
    @Test fun aTombstoneIsFinal() {
        val r=fold(text("1","a",0,"hi"),NativeRow("a:1","a",10,1,"deleted"),text("1","a",20,"again",rev=2))
        assertTrue(r.messages.single().deleted);assertNull(r.messages.single().text)
    }
    @Test fun aRevisionBeforeItsOriginalWaits() {
        val r=fold(text("1","a",10,"edit",rev=1))
        assertTrue(r.messages.isEmpty())
    }
    @Test fun reactionsLatestPerSenderAndEmptyRemoves() {
        val m=text("1","a",0,"hi")
        fun react(from:String,ts:Long,e:String)=NativeRow("$from:r$ts",from,ts,0,"reaction",targetAuthor="a",targetLogicalId="1",emoji=e)
        val r=fold(m,react("b",10,"👍"),react("b",20,"🔥"),react("c",5,"😂"),react("c",30,""))
        assertEquals(mapOf("a:1" to mapOf("b" to "🔥")),r.reactions)
    }
    @Test fun aReactionToADeletedMessageIsDropped() {
        val r=fold(text("1","a",0,"hi"),NativeRow("a:1","a",5,1,"deleted"),
            NativeRow("b:r","b",10,0,"reaction",targetAuthor="a",targetLogicalId="1",emoji="👍"))
        assertTrue(r.reactions.isEmpty())
    }
    @Test fun readMarkersKeepTheHighest() {
        val r=fold(NativeRow("b:x","b",1,0,"read",upTo=50),NativeRow("b:y","b",2,0,"read",upTo=40))
        assertEquals(mapOf("b" to 50L),r.readUpTo)
    }
    @Test fun callsFromBothSides() {
        val r=fold(NativeRow("me:c","me",1,0,"call",callId="x",outcome="answered",durationMs=65_000),
            NativeRow("b:c","b",2,0,"call",callId="y",outcome="cancelled"))
        assertEquals("call:out:answered:65",r.messages[0].text);assertEquals("call:in:missed:-",r.messages[1].text)
        assertTrue(r.messages.all { it.notice && it.isCall })
    }
    /** This phone's own line of a call and the caller's record of it are one line; another call stays. */
    @Test fun aCallKeptHereAndTheCallersRecordAreOneLine() {
        val r=fold(NativeRow("b:own","b",1,0,"call",callId="x",outcome="answered",durationMs=60_000),
            NativeRow("b:theirs","b",2,0,"call",callId="x",outcome="answered",durationMs=62_000),
            NativeRow("b:next","b",3,0,"call",callId="y",outcome="cancelled"),
            NativeRow("me:mine","me",4,0,"call",callId="x",outcome="answered",durationMs=1_000))
        assertEquals(listOf("b:own","b:next","me:mine"),r.messages.map { it.id })
    }
    @Test fun mediaCaptionAndPrivacy() {
        val photo=NativeRow("b:p","b",1,0,"media",caption="look",mediaKind="photo")
        val voice=NativeRow("b:v","b",2,0,"media",mediaKind="voice")
        val r=NativeRowFold.fold(listOf(photo,voice),texts,"me") { _,kind -> kind!="voice" }
        assertEquals(1,r.messages.size);assertEquals("look",r.messages[0].text);assertEquals("photo",r.messages[0].mediaKind)
    }
    @Test fun unreadableAndNewerAreNotices() {
        val r=fold(NativeRow("b:u","b",1,0,"unreadable"),NativeRow("b:n","b",2,0,"something-new"))
        assertEquals(listOf("UNREADABLE","NEW"),r.messages.map { it.text });assertTrue(r.messages.all { it.notice })
    }
    @Test fun replyAndForward() {
        val r=fold(NativeRow("b:r","b",1,0,"text",text="yes",replyAuthor="me",replyLogicalId="9",replyQuote="q?",forwardAuthor="z"))
        val m=r.messages.single()
        assertEquals("me:9",m.replyId);assertEquals("q?",m.replyText);assertEquals("z",m.forwardedFrom)
    }
    @Test fun duplicateOriginalsKeepTheFirst() = assertEquals("first",fold(text("1","a",0,"first"),text("1","a",1,"second")).messages.single().text)
    @Test fun aVoiceMessageKeepsItsAttachmentUntilDeleted() {
        val voice=ChatAttachment("voice","f1","k1","audio/webm",null,900,4200,listOf(10,200))
        val row=NativeRow("a:1","a",0,0,"media",caption="",mediaKind="voice",attachment=voice)
        assertEquals(voice,fold(row).messages.single().attachment)
        val gone=fold(row,NativeRow("a:1","a",10,1,"deleted")).messages.single()
        assertTrue(gone.deleted);assertNull(gone.attachment)
    }
    // A «remove» and a group's «clear».
    private fun remove(id:String,from:String,ts:Long,author:String,logical:String)=NativeRow("$from:$id",from,ts,0,"remove",targetAuthor=author,targetLogicalId=logical)
    @Test fun eitherSideOfADirectChatRemovesAnyOfItsMessages() {
        val r=fold(text("1","a",0,"hi"),text("2","me",5,"yo"),remove("r1","me",10,"a","1"),remove("r2","a",11,"me","2"))
        assertTrue(r.messages.all { it.deleted && it.text==null })
    }
    @Test fun aRemovalBeforeItsTargetStillApplies() = assertTrue(fold(remove("r","a",1,"a","1"),text("1","a",0,"hi")).messages.single().deleted)
    @Test fun inAGroupOnlyTheAuthorOrAModeratorRemoves() {
        val rows=listOf(text("1","a",0,"hi"),text("2","b",1,"yo"),remove("r1","c",10,"a","1"),remove("r2","b",11,"b","2"))
        val plain=NativeRowFold.fold(rows,texts,"me",group=true)
        assertEquals(listOf(false,true),plain.messages.map { it.deleted })
        val moderated=NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("c"))
        assertEquals(listOf(true,true),moderated.messages.map { it.deleted })
    }
    @Test fun aGroupClearByAClearerHidesWhatCameBeforeAndSaysSo() {
        val t=FoldTexts("NEW","UNREADABLE","INVITE",{ _,_,_ -> "" },{ _,_ -> "" },"CLEARED")
        val rows=listOf(text("1","a",0,"old"),NativeRow("c:x","c",10,0,"clear",before=10),text("2","a",20,"new"))
        assertEquals(listOf("old","new"),NativeRowFold.fold(rows,t,"me",group=true).messages.map { it.text })
        val cleared=NativeRowFold.fold(rows,t,"me",group=true,moderators=setOf("c"))
        assertEquals(listOf("CLEARED","new"),cleared.messages.map { it.text });assertEquals(10L,cleared.clearedBefore)
        // A clear never reaches past its own time, nor counts in a direct chat.
        assertEquals(5L,NativeRowFold.fold(listOf(NativeRow("c:y","c",5,0,"clear",before=999)),t,"me",group=true,moderators=setOf("c")).clearedBefore)
        assertEquals(0L,NativeRowFold.fold(rows,t,"me").clearedBefore)
    }
    @Test fun aGroupRemovalKeepsItsFirstDecision() {
        val rows=listOf(text("1","a",0,"hi"),remove("r1","c",10,"a","1"))
        val first=NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("c"))
        assertEquals(mapOf("c:r1" to true),first.decided);assertTrue(first.messages.single().deleted)
        // «c» is no administrator any more: the removal it made then still counts; a decision against stays against.
        val later=NativeRowFold.fold(rows,texts,"me",group=true,kept=first.decided)
        assertTrue(later.messages.single().deleted);assertTrue(later.decided.isEmpty())
        assertEquals(false,NativeRowFold.fold(rows,texts,"me",group=true,kept=mapOf("c:r1" to false),moderators=setOf("c")).messages.single().deleted)
    }
    @Test fun aClearGoesByArrivalNotByTheSendersClocks() {
        val t=FoldTexts("NEW","UNREADABLE","INVITE",{ _,_,_ -> "" },{ _,_ -> "" },"CLEARED")
        // A message written after the clear by a phone whose clock is behind stays.
        val rows=listOf(text("1","a",50,"old"),NativeRow("c:x","c",100,0,"clear",before=100),text("2","b",10,"late clock"))
        assertEquals(listOf("CLEARED","late clock"),NativeRowFold.fold(rows,t,"me",group=true,moderators=setOf("c")).messages.map { it.text })
    }
    @Test fun aTextRowNeverCarriesAnAttachment() =
        assertNull(fold(NativeRow("a:1","a",0,0,"text",text="hi",attachment=ChatAttachment("file","f","k","x/y","n",1))).messages.single().attachment)
    // The latest pin wins; a removal takes it off; a deleted target shows none; in a
    // group only a moderator's pin counts.
    private fun pin(from:String,ts:Long,on:Boolean,target:String="1")=NativeRow("$from:p$ts",from,ts,0,"pin",targetAuthor="a",targetLogicalId=target,pinned=on)
    @Test fun theLatestPinWins() {
        assertEquals("a:1",fold(text("1","a",0,"hi"),text("2","a",1,"yo"),pin("b",10,true)).pinned)
        assertEquals("a:2",fold(text("1","a",0,"hi"),text("2","a",1,"yo"),pin("b",10,true),pin("a",20,true,"2")).pinned)
        assertNull(fold(text("1","a",0,"hi"),pin("b",10,true),pin("a",20,false)).pinned)
        assertNull(fold(text("1","a",0,"hi"),NativeRow("a:1","a",5,1,"deleted"),pin("b",10,true)).pinned)
        assertNull(fold(text("1","a",0,"hi"),pin("b",10,true,"9")).pinned)
        assertTrue(fold(text("1","a",0,"hi"),pin("b",10,true)).messages.size==1)
    }
    @Test fun anUnpinOfAnotherMessageChangesNothingAndOrderDoesNotMatter() {
        assertEquals("a:1",fold(text("1","a",0,"hi"),text("2","a",1,"yo"),pin("b",10,true),pin("a",20,false,"2")).pinned)
        // Stored out of time order: the unpin read first still takes off the pin made before it.
        assertNull(fold(text("1","a",0,"hi"),pin("a",20,false),pin("b",10,true)).pinned)
    }
    @Test fun aPinDatedFarAheadIsIgnored() {
        val now=1_000_000L
        val rows=listOf(text("1","a",0,"hi"),text("2","a",1,"yo"),pin("b",10,true),pin("a",now+NativeRowFold.PIN_SKEW_MS+1,true,"2"))
        assertEquals("a:1",NativeRowFold.fold(rows,texts,"me",now=now).pinned)
    }
    @Test fun inAGroupOnlyAModeratorPins() {
        val rows=listOf(text("1","a",0,"hi"),pin("b",10,true))
        assertNull(NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("a")).pinned)
        assertEquals("a:1",NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("b")).pinned)
    }

    private fun ttl(from:String,ts:Long,seconds:Long)=NativeRow("$from:t$ts",from,ts,0,"ttl",ttl=seconds)
    private val day=86_400_000L
    @Test fun messagesWrittenWhileTheTimeIsSetGoWhenItPasses() {
        val now=10*day
        val rows=listOf(text("1","a",0,"before"),ttl("b",1000,86_400),text("2","a",2000,"old"),text("3","b",now-1000,"fresh"))
        val r=NativeRowFold.fold(rows,texts,"me",now=now)
        assertEquals(listOf("a:1","b:3"),r.messages.map { it.id }) // no notice words here: no notice line
        assertEquals(listOf("a:2"),r.expired)
        assertEquals(86_400L,r.ttl)
    }
    @Test fun turningItOffKeepsWhatCameAfter() {
        val now=10*day
        val rows=listOf(ttl("b",1000,86_400),text("1","a",2000,"gone"),ttl("a",3000,0),text("2","a",4000,"kept"))
        val r=NativeRowFold.fold(rows,texts,"me",now=now)
        assertEquals(listOf("a:1"),r.expired)
        assertEquals(0L,r.ttl)
        assertTrue(r.messages.any { it.id=="a:2" })
    }
    @Test fun theNoticeSaysWhoChangedIt() {
        val words=FoldTexts("NEW","UNREADABLE","INVITE",{ _,_,_ -> "" },{ _,_ -> "" },ttl={ mine,s -> "ttl:$mine:$s" })
        val r=NativeRowFold.fold(listOf(ttl("me",10,604_800),ttl("b",20,0)),words,"me",now=1000L)
        assertEquals(listOf("ttl:true:604800","ttl:false:0"),r.messages.map { it.text })
        assertTrue(r.messages.all { it.notice })
    }
    @Test fun aTimeDatedFarAheadOrNotAModeratorsInAGroupIsIgnored() {
        val now=10*day
        val far=listOf(ttl("b",now+NativeRowFold.PIN_SKEW_MS+1,86_400),text("1","a",1000,"hi"))
        assertEquals(0L,NativeRowFold.fold(far,texts,"me",now=now).ttl)
        val rows=listOf(ttl("b",1000,86_400),text("1","a",2000,"hi"))
        assertTrue(NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("a"),now=now).expired.isEmpty())
        assertEquals(listOf("a:1"),NativeRowFold.fold(rows,texts,"me",group=true,moderators=setOf("b"),now=now).expired)
    }
    @Test fun aPinnedMessageThatWentIsNoLongerPinned() {
        val now=10*day
        val rows=listOf(ttl("b",1000,86_400),text("1","a",2000,"hi"),pin("b",3000,true))
        assertNull(NativeRowFold.fold(rows,texts,"me",now=now).pinned)
    }
    @Test fun aChangeDatedBackNeverTakesWhatCameBeforeIt() {
        val now=10*day
        // The peer's change claims an old time but came after the messages: they stay.
        val rows=listOf(text("1","a",2000,"kept"),text("2","me",3000,"mine"),ttl("a",1000,86_400),text("3","a",4000,"after"))
        val r=NativeRowFold.fold(rows,texts,"me",now=now)
        assertEquals(listOf("a:3"),r.expired)
        assertTrue(r.messages.map { it.id }.containsAll(listOf("a:1","me:2")))
    }
    @Test fun theNoticeCannotBeDeletedAwayAndGiftsAndCallsStay() {
        val now=10*day
        val gift=NativeRow("a:g","a",2000,0,"gift",giftAsset="USDT",giftAmount="1")
        val rows=listOf(ttl("b",1000,86_400),NativeRow("b:t1000","b",1500,1,"deleted"),gift,text("1","a",3000,"gone"))
        val words=FoldTexts("NEW","UNREADABLE","INVITE",{ _,_,_ -> "" },{ _,_ -> "gift" },ttl={ _,s -> "ttl:$s" })
        val r=NativeRowFold.fold(rows,words,"me",now=now)
        assertEquals(listOf("b:t1000","a:g"),r.messages.map { it.id })
        assertTrue(r.messages.none { it.deleted })
        assertEquals(listOf("a:1"),r.expired)
    }
    @Test fun aMessageDatedBackStillGoesAndAReplyLosesItsQuote() {
        val now=10*day
        val reply=NativeRow("me:2","me",now-1000,0,"text",text="ok",replyAuthor="a",replyLogicalId="1",replyQuote="secret")
        val rows=listOf(ttl("b",5000,86_400),text("1","a",10,"secret"),reply)
        val r=NativeRowFold.fold(rows,texts,"me",now=now)
        assertEquals(listOf("a:1"),r.expired)
        assertNull(r.messages.single { it.id=="me:2" }.replyText)
    }
}
