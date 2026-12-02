package com.skammessenger.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatTouchesTest {
    @Test fun aTakeNamesEachChatOnceAndEmptiesTheSet() {
        ChatTouches.take()
        ChatTouches.touch("dm:a");ChatTouches.touch("group:7");ChatTouches.touch("dm:a")
        assertEquals(setOf("dm:a","group:7"),ChatTouches.take())
        assertEquals(emptySet<String>(),ChatTouches.take())
    }
    @Test fun tooManyTouchesAskForAWholeRead() {
        ChatTouches.take()
        repeat(5000) { ChatTouches.touch("dm:$it") }
        assertNull(ChatTouches.take())
        ChatTouches.touch("dm:x")
        assertEquals(setOf("dm:x"),ChatTouches.take())
    }
}
