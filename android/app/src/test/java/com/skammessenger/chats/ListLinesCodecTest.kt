package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat list's kept lines. */
class ListLinesCodecTest {
    private fun msg(id:String,text:String?,ts:Long=1000L)=FoldedMessage(id=id,sender="peer",ts=ts,revision=3L,text=text)

    @Test fun keepsWhatTheRowShows() {
        val call=FoldedMessage(id="c1",sender="me",ts=5L,revision=0L,text="Missed call",notice=true,isCall=true,callDirection="in",callOutcome="missed")
        val photo=FoldedMessage(id="p1",sender="peer",ts=6L,revision=0L,text="look",mediaKind="photo",mediaId="m-1",mentions=listOf("me"),editedAt=7L)
        val kept=mapOf(
            "dm:a" to ListLinesCodec.Kept("3:5:0:0:v",ChatSummary.Line(call,1,false,false),null),
            "group:7" to ListLinesCodec.Kept("9:6:2:0",ChatSummary.Line(photo,50,true,true),812),
            "dm:b" to ListLinesCodec.Kept("0:0:0:0:v",ChatSummary.Line(null,0,false,false,nothing=true),null))
        val back=ListLinesCodec.decode(ListLinesCodec.encode(kept,emptyMap(),"ru-RU"),"ru-RU")
        assertEquals(3,back.size)
        val a=back.getValue("dm:a");assertEquals("3:5:0:0:v",a.signature);assertEquals(1,a.line.unread);assertNull(a.deep)
        val c=a.line.last!!;assertTrue(c.isCall && c.notice);assertEquals("missed",c.callOutcome);assertEquals("in",c.callDirection);assertEquals("Missed call",c.text)
        val g=back.getValue("group:7");assertTrue(g.line.mentioned && g.line.more);assertEquals(812,g.deep)
        val p=g.line.last!!;assertEquals("photo",p.mediaKind);assertEquals("",p.mediaId);assertEquals(listOf("me"),p.mentions);assertEquals(7L,p.editedAt)
        assertEquals("the attachment's own id is not kept","",p.mediaId)
        val b=back.getValue("dm:b");assertNull(b.line.last);assertTrue(b.line.nothing)
    }
    /** The newest chats keep their message's blurred preview; the older ones and
     * an oversized one do not. */
    @Test fun theNewestChatsKeepTheirPicture() {
        val pic="A".repeat(900)
        fun photo(id:String,thumb:String?)=FoldedMessage(id=id,sender="peer",ts=6L,revision=0L,text=null,mediaKind="photo",mediaId="m",mediaThumb=thumb)
        val kept=(0 until ListLinesCodec.THUMBS_MAX+5).associate { i -> "dm:$i" to ListLinesCodec.Kept("s",ChatSummary.Line(photo("p$i",pic),0,false,false),null) }+
            ("dm:big" to ListLinesCodec.Kept("s",ChatSummary.Line(photo("pb","B".repeat(ListLinesCodec.THUMB_CHARS+1)),0,false,false),null))
        val order=(0 until ListLinesCodec.THUMBS_MAX+5).associate { i -> "dm:$i" to (10_000L-i) }+("dm:big" to 20_000L)
        val back=ListLinesCodec.decode(ListLinesCodec.encode(kept,order,"ru"),"ru")
        assertNull("too long to keep",back.getValue("dm:big").line.last!!.mediaThumb)
        assertEquals(pic,back.getValue("dm:0").line.last!!.mediaThumb)
        assertNull("past the newest ones",back.getValue("dm:${ListLinesCodec.THUMBS_MAX+4}").line.last!!.mediaThumb)
    }
    @Test fun aDirectChatKeepsItsName() {
        val kept=mapOf("dm:a" to ListLinesCodec.Kept("s",ChatSummary.Line(null,0,false,false),null,"Анна"),
            "group:3" to ListLinesCodec.Kept("s",ChatSummary.Line(null,0,false,false),null,"not a group's"))
        val back=ListLinesCodec.decode(ListLinesCodec.encode(kept,emptyMap(),"ru"),"ru")
        assertEquals("Анна",back.getValue("dm:a").name)
        assertNull("a group's title comes from its view, never from here",back.getValue("group:3").name)
    }
    @Test fun aGroupKeepsItsTitleAndAChatItsMute() {
        val kept=mapOf("group:3" to ListLinesCodec.Kept("s",ChatSummary.Line(null,0,false,false),null,title="Семья",muted=-1L),
            "dm:a" to ListLinesCodec.Kept("s",ChatSummary.Line(null,0,false,false),null,"Анна",title="not a chat's",muted=1700L))
        val back=ListLinesCodec.decode(ListLinesCodec.encode(kept,emptyMap(),"ru"),"ru")
        assertEquals("Семья",back.getValue("group:3").title);assertEquals(-1L,back.getValue("group:3").muted)
        assertNull("a direct chat's title is its name",back.getValue("dm:a").title);assertEquals(1700L,back.getValue("dm:a").muted)
        val old=ListLinesCodec.decode("{\"v\":${ListLinesCodec.VERSION},\"locale\":\"ru\",\"chats\":{\"group:4\":{\"sig\":\"s\",\"u\":0}}}".toByteArray(),"ru")
        assertNull("kept before titles were",old.getValue("group:4").title);assertEquals(0L,old.getValue("group:4").muted)
    }
    @Test fun anotherLanguageOrVersionKeepsNothing() {
        val bytes=ListLinesCodec.encode(mapOf("dm:a" to ListLinesCodec.Kept("1:1:0:0:v",ChatSummary.Line(msg("x","hi"),0,false,false),null)),emptyMap(),"ru-RU")
        assertEquals(emptyMap<String,ListLinesCodec.Kept>(),ListLinesCodec.decode(bytes,"en-US"))
        assertEquals("lines of version 1 (no pictures) are read again",emptyMap<String,ListLinesCodec.Kept>(),
            ListLinesCodec.decode("{\"v\":1,\"locale\":\"ru-RU\",\"chats\":{\"dm:a\":{\"sig\":\"s\",\"u\":0}}}".toByteArray(),"ru-RU"))
        assertEquals(emptyMap<String,ListLinesCodec.Kept>(),ListLinesCodec.decode("{\"v\":99,\"locale\":\"ru-RU\",\"chats\":{}}".toByteArray(),"ru-RU"))
        assertEquals("unreadable bytes are no lines",emptyMap<String,ListLinesCodec.Kept>(),ListLinesCodec.decode("{oops".toByteArray(),"ru-RU"))
    }
    @Test fun textIsClippedAndOnlyChatKeysAreRead() {
        val long="я".repeat(500)+"😀"
        val back=ListLinesCodec.decode(ListLinesCodec.encode(mapOf("dm:a" to ListLinesCodec.Kept("s",ChatSummary.Line(msg("x",long),0,false,false),null)),emptyMap(),"en"),"en")
        assertEquals(ListLinesCodec.TEXT_MAX,back.getValue("dm:a").line.last!!.text!!.codePointCount(0,back.getValue("dm:a").line.last!!.text!!.length))
        val forged="{\"v\":${ListLinesCodec.VERSION},\"locale\":\"en\",\"chats\":{\"system\":{\"sig\":\"s\",\"u\":1},\"dm:z\":{\"sig\":\"s\",\"u\":-4},\"dm:y\":{\"sig\":\"s\",\"u\":2}}}"
        assertEquals(setOf("dm:y"),ListLinesCodec.decode(forged.toByteArray(),"en").keys)
    }
    @Test fun theNewestChatsAreKeptWhenThereAreTooMany() {
        val kept=(0 until ListLinesCodec.CHATS_MAX+5).associate { "dm:$it" to ListLinesCodec.Kept("s",ChatSummary.Line(null,0,false,false),null) }
        val order=(0 until ListLinesCodec.CHATS_MAX+5).associate { "dm:$it" to it.toLong() }
        val back=ListLinesCodec.decode(ListLinesCodec.encode(kept,order,"en"),"en")
        assertEquals(ListLinesCodec.CHATS_MAX,back.size)
        assertTrue("the oldest are left out",(0 until 5).none { "dm:$it" in back })
    }
}
