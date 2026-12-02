package com.skammessenger.chats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The join rules of group-join.js / native-group-invite.js, natively. */
class GroupJoinTest {
    private val now=1792584000000L
    private val day=86400_000L
    private fun settings(vararg kv:Pair<String,String>)=JSONObject().also { o -> kv.forEach { (k,v) -> o.put(k,v) } }

    @Test fun modes() {
        assertEquals(GroupJoin.Mode("auto",0),GroupJoin.mode(null))
        assertEquals(GroupJoin.Mode("auto",0),GroupJoin.mode(JSONObject()))
        assertEquals(GroupJoin.Mode("contacts",5),GroupJoin.mode(settings("sm_group_join" to "{\"mode\":\"contacts\",\"since\":5}")))
        assertEquals("an unreadable choice never joins by itself",GroupJoin.Mode("invite",0),GroupJoin.mode(settings("sm_group_join" to "{oops")))
        assertEquals(GroupJoin.Mode("invite",0),GroupJoin.mode(settings("sm_group_join" to "{\"mode\":\"auto\",\"since\":1.5}")))
    }
    @Test fun requestedGroupsLastAWeek() {
        val s=settings("sm_group_requested" to "{\"7\":${now-day},\"8\":${now-8*day},\"9\":${now+day}}")
        assertEquals(now-day,GroupJoin.requestedAt(s,7,now))
        assertNull("a week later the request is gone",GroupJoin.requestedAt(s,8,now))
        assertNull("not dated ahead",GroupJoin.requestedAt(s,9,now))
        assertNull(GroupJoin.requestedAt(s,10,now))
        assertNull(GroupJoin.requestedAt(settings("sm_group_requested" to "nope"),7,now))
    }
    @Test fun acceptance() {
        val invite=GroupJoin.Mode("invite",0);val auto=GroupJoin.Mode("auto",now-day);val contacts=GroupJoin.Mode("contacts",0)
        assertTrue("asked for: accepted in any mode, whatever its date",GroupJoin.acceptsAutomatically(invite,now-day,now-2*day,now,false))
        assertFalse(GroupJoin.acceptsAutomatically(invite,null,now,now,true))
        assertTrue(GroupJoin.acceptsAutomatically(auto,null,now,now,false))
        assertFalse("before the choice: a card",GroupJoin.acceptsAutomatically(auto,null,now-2*day,now,false))
        assertTrue(GroupJoin.acceptsAutomatically(contacts,null,now,now,true))
        assertFalse(GroupJoin.acceptsAutomatically(contacts,null,now,now,false))
        assertFalse("dated ahead of this phone: waits",GroupJoin.acceptsAutomatically(auto,now-day,now+3600_000,now,true))
    }
    @Test fun hiddenRows() {
        val invite=GroupJoin.Mode("invite",0)
        assertTrue(GroupJoin.hidden(invite,"me","me",1,{ false }))
        assertFalse(GroupJoin.hidden(invite,"me","x",1,{ true }))
        assertTrue("asked for by a link: no card",GroupJoin.hidden(invite,"me","x",1,{ false },asked=true))
    }
}
