package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ChatMentions against the rules of public/js/mentions.js. */
class ChatMentionsTest {
    private val a=ChatMentions.Member("AAAAAAAAkeyA","nikson","Никита Петров")
    private val b=ChatMentions.Member("BBBBBBBBkeyB",null,"Анна Ли")
    private val c=ChatMentions.Member("CCCCCCCCkeyC",null,null)
    private val all=listOf(a,b,c)

    @Test fun tokenIsTheHandleThenTheFirstNameWordThenTheKey() {
        assertEquals("nikson",ChatMentions.token(a));assertEquals("Анна",ChatMentions.token(b));assertEquals("CCCCCCCC",ChatMentions.token(c))
    }
    @Test fun collectsTaggedMembersOnceInOrderButNeverMe() {
        assertEquals(listOf("BBBBBBBBkeyB","AAAAAAAAkeyA"),ChatMentions.collect("@анна и @Nikson, @nikson again",all,"me"))
        assertEquals(emptyList<String>(),ChatMentions.collect("@nikson",all,"AAAAAAAAkeyA"))
    }
    @Test fun anEmailOrAGluedAtIsNotATag() = assertEquals(emptyList<String>(),ChatMentions.collect("mail x@nikson or @@nikson",all,"me"))
    @Test fun trailingDotsAndDashesAreNotPartOfTheToken() = assertEquals(listOf("AAAAAAAAkeyA"),ChatMentions.collect("hi @nikson.",all,"me"))
    @Test fun typingQueryIsTheWordAfterAnAtBeforeTheCursor() {
        assertEquals("ни",ChatMentions.typing("привет @ни"));assertEquals("",ChatMentions.typing("@"));assertNull(ChatMentions.typing("mail x@ni"))
    }
    @Test fun candidatesRankHandleThenNameThenWord() {
        assertEquals(listOf("AAAAAAAAkeyA"),ChatMentions.candidates("nik",all,"me").map { it.account })
        assertEquals(listOf("AAAAAAAAkeyA"),ChatMentions.candidates("петр",all,"me").map { it.account })
        assertEquals(3,ChatMentions.candidates("",all,"me").size)
    }
    @Test fun spansCoverTheTokens() {
        val text="hi @nikson and @Анна"
        assertEquals(listOf(Triple(3,10,"AAAAAAAAkeyA"),Triple(15,20,"BBBBBBBBkeyB")),ChatMentions.spans(text,listOf("AAAAAAAAkeyA","BBBBBBBBkeyB"),all))
    }
}
