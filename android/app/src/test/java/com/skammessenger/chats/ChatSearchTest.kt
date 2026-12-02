package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The in-chat message search (ChatSearch, NativeChatView). */
class ChatSearchTest {
    private fun b(key:String,text:String,deleted:Boolean=false,quote:String?=null,file:String?=null)=
        ChatLine.Bubble(key,false,text,"12:00",replyQuote=quote,deleted=deleted,attachment=file?.let { ChatLine.AttachmentLine("file",it,"1 KB") })

    @Test fun caseIsIgnored() { assertTrue(ChatSearch.hits("Привет, Мир","мир"));assertTrue(ChatSearch.hits("HELLO","hello")) }
    @Test fun emptyQueryMatchesNothing() { assertFalse(ChatSearch.hits("text",""));assertEquals(emptyList<IntRange>(),ChatSearch.ranges("text","")) }
    @Test fun rangesDoNotOverlap() = assertEquals(listOf(0 until 2,2 until 4),ChatSearch.ranges("aaaa","aa"))
    @Test fun rangesLieOnTheShownText() = assertEquals(listOf(8 until 11),ChatSearch.ranges("Встреча Мир завтра","мир"))
    @Test fun matchesTextFileAndQuoteOldestFirst() {
        val lines=listOf(ChatLine.Day("d","Сегодня"),b("1","план на день"),b("2","другое",file="План.pdf"),b("3","ок",quote="План готов"),b("4","нет"))
        assertEquals(listOf("1","2","3"),ChatSearch.matches(lines,"план"))
    }
    @Test fun deletedNeverMatches() = assertEquals(emptyList<String>(),ChatSearch.matches(listOf(b("1","секрет",deleted=true)),"секрет"))
}
