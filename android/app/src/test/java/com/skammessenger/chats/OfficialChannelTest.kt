package com.skammessenger.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «S.K.A.M - news»: what an account keeps of the channel, its unread posts, its show played once, leaving and joining,
 * notifications, the search that finds it. */
class OfficialChannelTest {
    private val posts=listOf(OfficialChannel.Post("a",1_000L,"A","a"),OfficialChannel.Post("b",2_000L,"B","b"))
    @Test fun aNewAccountHasEveryPostUnreadAndTheShowToPlay() {
        val s=OfficialChannel.of(null)
        assertEquals(2,OfficialChannel.unread(s,posts));assertFalse(s.played)
    }
    @Test fun openingReadsEveryPostAndPlaysTheShowOnce() {
        val s=OfficialChannel.opened(OfficialChannel.State(),posts)
        assertEquals(0,OfficialChannel.unread(s,posts));assertTrue(s.played)
        assertEquals(s,OfficialChannel.opened(s,posts))
    }
    @Test fun aLaterPostIsUnreadAgainButTheShowDoesNotReplay() {
        val s=OfficialChannel.opened(OfficialChannel.State(),posts)
        val more=posts+OfficialChannel.Post("c",3_000L,"C","c")
        assertEquals(1,OfficialChannel.unread(s,more));assertTrue(OfficialChannel.of(OfficialChannel.json(s)).played)
    }
    @Test fun keptAndReadBack() {
        val s=OfficialChannel.State(2_000L,true)
        assertEquals(s,OfficialChannel.of(OfficialChannel.json(s)))
        assertEquals(OfficialChannel.State(),OfficialChannel.of(org.json.JSONObject("""{"read":-5,"played":"x"}""")))
        assertEquals(OfficialChannel.State(),OfficialChannel.of("not an object"))
    }
    @Test fun theServersPostsInTheAppsLanguageOldestFirst() {
        val raw=org.json.JSONArray("""[
            {"id":"themes","at":3000,"cover":false,"ru":{"title":"Темы","text":"Новые темы."},"en":{"title":"Themes","text":"New themes."}},
            {"id":"welcome","at":1000,"cover":true,"ru":{"title":"Привет","text":"Добро пожаловать."},"en":{"title":"Hi","text":"Welcome."}},
            {"id":"Bad Id","at":2000,"ru":{"title":"x","text":"x"},"en":{"title":"x","text":"x"}},
            {"id":"empty","at":2500,"ru":{"title":"","text":"x"},"en":{"title":"","text":"x"}},
            {"id":"noru","at":2600,"en":{"title":"Only","text":"English."}}]""")
        val ru=OfficialChannel.posts(raw,"ru")
        assertEquals(listOf("welcome","noru","themes"),ru.map { it.id })
        assertEquals("Привет",ru[0].title);assertTrue(ru[0].cover);assertEquals("Only",ru[1].title)
        assertEquals("Hi",OfficialChannel.posts(raw,"de")[0].title)
        assertEquals("Привет",OfficialChannel.posts(raw,"uk")[0].title)
        assertEquals(emptyList<OfficialChannel.Post>(),OfficialChannel.posts("nothing","ru"))
    }
    @Test fun leftNotifyKeptAndTheServersWordTaken() {
        val s=OfficialChannel.State(2_000L,true,left=true,notify=false)
        assertEquals(s,OfficialChannel.of(OfficialChannel.json(s)))
        val joined=OfficialChannel.withServer(s,org.json.JSONObject("""{"left":false,"notify":true}"""))
        assertEquals(OfficialChannel.State(2_000L,true,left=false,notify=true),joined)
        assertEquals(joined,OfficialChannel.withServer(joined,org.json.JSONObject("""{"left":"no","notify":true}""")))
        assertEquals(joined,OfficialChannel.withServer(joined,null))
        assertFalse("never notified while left",OfficialChannel.withServer(joined,org.json.JSONObject("""{"left":true,"notify":true}""")).notify)
    }
    @Test fun aLeftChannelCountsNoUnreadAndItsFootAsksToJoinThenToNotify() {
        val left=OfficialChannel.State(left=true)
        assertEquals(0,OfficialChannel.unread(left,posts))
        assertEquals(OfficialChannel.Foot.JOIN,OfficialChannel.foot(left))
        assertEquals(OfficialChannel.Foot.NOTIFY,OfficialChannel.foot(OfficialChannel.State()))
        assertEquals(OfficialChannel.Foot.NONE,OfficialChannel.foot(OfficialChannel.State(notify=true)))
        assertEquals("opening keeps its place",left.copy(read=2_000L,played=true),OfficialChannel.opened(left,posts))
    }
    @Test fun theSearchFindsItBySkam() {
        for(q in listOf("SKAM","skam","S.K.A.M","s.k.a.m - news","news","SKAM news"))assertTrue(q,OfficialChannel.matches(q))
        for(q in listOf("","s","QA Day","skype","official"))assertFalse(q,OfficialChannel.matches(q))
        assertEquals("S.K.A.M - news",OfficialChannel.NAME)
    }
}
