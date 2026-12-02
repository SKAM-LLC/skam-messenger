package com.skammessenger.chats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The incoming choice of incoming-policy.js allowsIncoming, natively. */
class IncomingPolicyTest {
    private val friend="F".repeat(42)+"A";private val stranger="S".repeat(42)+"A"
    private fun state(messages:String,media:String,voice:String)=
        JSONObject("{\"policy\":{\"messages\":\"$messages\",\"media\":\"$media\",\"voice\":\"$voice\",\"updatedAt\":5},\"mutual\":[\"$friend\"]}")

    @Test fun kinds() {
        val p=IncomingPolicy.parse(state("all","mutual","none"))!!
        assertTrue(p.accepts(stranger,"message"))
        assertTrue(p.accepts(friend,"media"));assertFalse(p.accepts(stranger,"media"))
        assertFalse("nobody sends voice",p.accepts(friend,"voice"))
    }
    @Test fun messagesGateEverything() {
        val p=IncomingPolicy.parse(state("mutual","all","all"))!!
        assertFalse(p.accepts(stranger,"media"));assertTrue(p.accepts(friend,"voice"))
    }
    @Test fun strictParse() {
        assertNull(IncomingPolicy.parse(state("all","maybe","all")))
        assertNull(IncomingPolicy.parse(JSONObject("{\"policy\":{\"messages\":\"all\",\"media\":\"all\",\"voice\":\"all\"},\"mutual\":[\"short\"]}")))
        assertNull(IncomingPolicy.parse(JSONObject("{\"policy\":{\"messages\":\"all\",\"media\":\"all\",\"voice\":\"all\"}}")))
        assertNull(IncomingPolicy.parse(null))
    }
    @Test fun keptAndReadBack() {
        val p=IncomingPolicy.parse(state("all","mutual","none"))!!
        val back=IncomingPolicy.parse(p.toJson())!!
        assertEquals(listOf("all","mutual","none"),listOf(back.messages,back.media,back.voice))
        assertEquals(setOf(friend),back.mutual)
    }
}
