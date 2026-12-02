package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** «S.K.A.M — system»'s kept messages: a code only while its session may use it. */
class SystemChatTest {
    private val m=SystemChat.Message("s1",1_000L,"123456",301_000L,SystemChat.State.WAITING)
    @Test fun keepsTheCodeWhileWaiting() {
        val back=SystemChat.of(SystemChat.json(listOf(m)))
        assertEquals(listOf(m),back)
    }
    @Test fun anEndedSessionDropsItsCode() {
        val ended=SystemChat.ended(listOf(m),"s1",SystemChat.State.DONE)
        assertNull(ended[0].code);assertEquals(SystemChat.State.DONE,ended[0].state)
        assertFalse("never written either",SystemChat.json(ended).toString().contains("123456"))
    }
    @Test fun aCodePastItsTimeIsGone() {
        val now=SystemChat.current(listOf(m),302_000L)
        assertNull(now[0].code);assertEquals(SystemChat.State.ENDED,now[0].state)
        assertEquals("123456",SystemChat.current(listOf(m),300_000L)[0].code)
    }
    @Test fun refusesWhatIsNotAMessage() {
        val raw=org.json.JSONArray("""[{"id":"a b","ts":1,"state":"DONE"},{"id":"ok","ts":2,"state":"NOPE"},{"id":"w","ts":3,"state":"WAITING","code":"12"},{"id":"d","ts":4,"state":"DONE","code":"123456"}]""")
        val list=SystemChat.of(raw)
        assertEquals(listOf("w","d"),list.map { it.id })
        assertEquals(SystemChat.State.ENDED,list[0].state)
        assertNull("a finished one keeps no code",list[1].code)
        assertEquals(emptyList<SystemChat.Message>(),SystemChat.of("not an array"))
    }
    @Test fun keepsTheLastThirty() {
        var list=emptyList<SystemChat.Message>()
        repeat(40) { list=SystemChat.added(list,SystemChat.Message("m$it",it.toLong(),null,0,SystemChat.State.DONE)) }
        assertEquals(30,list.size);assertEquals("m39",list.last().id);assertEquals("m10",list.first().id)
    }
}
