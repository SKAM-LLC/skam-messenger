package com.skammessenger.chats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pinned and archived chats kept in the account's settings. */
class ChatOrgTest {
    @Test fun pinPutsTheChatFirstOnce() {
        val o=ChatOrg().apply("dm:a","pin",1).apply("group:7","pin",2).apply("dm:a","pin",3)
        assertEquals(listOf("dm:a","group:7"),o.pinned)
    }
    @Test fun archivingUnpinsAndPinningUnarchives() {
        val archived=ChatOrg().apply("dm:a","pin",1).apply("dm:a","archive",5)
        assertTrue(archived.pinned.isEmpty());assertEquals(5L,archived.archived["dm:a"])
        val back=archived.apply("dm:a","pin",6)
        assertEquals(listOf("dm:a"),back.pinned);assertTrue(back.archived.isEmpty())
        assertTrue(back.apply("dm:a","unpin",7).pinned.isEmpty())
        assertTrue(archived.apply("dm:a","unarchive",8).archived.isEmpty())
    }
    @Test fun readBackDropsWhatIsNotAChatKey() {
        val saved=ChatOrg(listOf("dm:a","group:12"),mapOf("dm:b" to 9L)).toJson()
        saved.getJSONArray("pinned").put("evil").put("group:x")
        saved.getJSONObject("archived").put("nothing",1)
        val o=ChatOrg.of(saved)
        assertEquals(listOf("dm:a","group:12"),o.pinned)
        assertEquals(mapOf("dm:b" to 9L),o.archived)
        assertEquals(ChatOrg(),ChatOrg.of(null))
        assertEquals(ChatOrg(),ChatOrg.of(JSONObject().put("pinned","x")))
    }
}
