package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.SpaceManifest.Category
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Perm
import com.skammessenger.spaces.SpaceManifest.Role
import com.skammessenger.spaces.SpaceRights.GroupState

/** The roles' rights laid onto a text channel's group. */
class SpaceRightsTest {
    private fun acct(c:Char)=c.toString().repeat(43)
    private val boss=acct('O');private val ann=acct('A');private val bob=acct('B');private val cat=acct('C')
    private val doc=SpaceManifest(2,"https://app.skammessenger.com:8443","S".repeat(22),boss,1,null,"Студия",
        listOf(Role("admin","Админ",0x7FD6D2,Perm.ALL),Role("mod","Модератор",0x8DB4FF,Perm.DEFAULT or Perm.DELETE_ANY),
            Role("staff","Сотрудник",0x97C7B1,Perm.DEFAULT,mapOf("news" to Level.READ))),
        listOf(Channel("general",201,"общий",Kind.TEXT,emptyList(),"gen"),Channel("news",202,"анонсы",Kind.TEXT,emptyList(),"gen"),
            Channel("plan",203,"Планёрка",Kind.VOICE,emptyList(),"gen")),
        mapOf(ann to "admin",bob to "staff",cat to "staff"),2_000,listOf(Category("gen","Общее")))
    private val general=doc.channels[0];private val news=doc.channels[1];private val plan=doc.channels[2]
    private val fresh=GroupState(emptySet(),emptyMap(),emptyMap(),true)

    @Test fun moderatorsBecomeAdministratorsWithTheirRoleRights() {
        val p=SpaceRights.plan(null,doc,general,fresh)
        assertEquals(listOf(ann),p.admin)
        assertEquals(mapOf(ann to (SpaceRights.GROUP_DELETE or SpaceRights.GROUP_RESTRICT)),p.rights)
        assertNull("members already write",p.membersWrite)
        assertTrue(p.restrict.isEmpty() && p.unadmin.isEmpty() && p.lift.isEmpty())
    }
    @Test fun aReadOnlyChannelStopsMembersWriting() {
        val p=SpaceRights.plan(null,doc,news,fresh)
        assertEquals(false,p.membersWrite)
        assertTrue("with members not writing at all, nobody needs a stop of their own",p.restrict.isEmpty())
        assertEquals(listOf(ann),p.admin)
    }
    @Test fun oneReaderAmongWritersGetsAStop() {
        val d=doc.copy(members=doc.members+(cat to "mod"))
        val p=SpaceRights.plan(null,d,news,fresh)
        assertEquals(listOf(ann,cat),p.admin)
        assertEquals(mapOf(ann to 10,cat to SpaceRights.GROUP_DELETE),p.rights)
        assertEquals(false,p.membersWrite)
        val mixed=d.copy(roles=d.roles.map { if(it.id=="staff")it else it }+Role("guest","Гость",0,Perm.DEFAULT),members=d.members+(acct('D') to "guest"))
        val q=SpaceRights.plan(null,mixed,news,fresh)
        assertNull(q.membersWrite)
        assertEquals(listOf(bob),q.restrict)
    }
    @Test fun theDocumentIsTheChannelsRule() {
        // Review 2026-10-25: a demotion or a lift that failed once is made again later, whatever the document before said.
        val after=doc.copy(revision=3,parent="a".repeat(64),members=doc.members+(ann to "staff"),
            roles=doc.roles.map { if(it.id=="staff")it.copy(access=emptyMap()) else it })
        val state=GroupState(setOf(ann,cat),mapOf(ann to 10,cat to 63),mapOf(bob to null,cat to 99L),true)
        val p=SpaceRights.plan(after,after,general,state)
        assertEquals("nobody moderates there now: both go",listOf(ann,cat),p.unadmin)
        assertTrue(p.admin.isEmpty())
        val n=SpaceRights.plan(after,after,news,GroupState(setOf(ann),mapOf(ann to 10),mapOf(bob to null,cat to 99L),false))
        assertEquals(true,n.membersWrite)
        assertEquals("bob writes there now; cat's stop has an end and stays",listOf(bob),n.lift)
    }
    @Test fun aTemporaryStopNeverStandsInForAReadersOwn() {
        val d=doc.copy(members=doc.members+(cat to "mod")+(acct('D') to "guest"),roles=doc.roles+Role("guest","Гость",0,Perm.DEFAULT))
        val p=SpaceRights.plan(null,d,news,GroupState(setOf(ann,cat),mapOf(ann to 10,cat to 2),mapOf(bob to 99L),true))
        assertEquals("bob's stop ends in an hour: one for good",listOf(bob),p.restrict)
        val q=SpaceRights.plan(null,d,news,GroupState(setOf(ann,cat),mapOf(ann to 10,cat to 2),mapOf(bob to null),true))
        assertTrue(q.restrict.isEmpty())
    }
    @Test fun voiceChannelsCarryNoMessageRules() {
        assertTrue(SpaceRights.plan(null,doc,plan,fresh).empty)
    }
}
