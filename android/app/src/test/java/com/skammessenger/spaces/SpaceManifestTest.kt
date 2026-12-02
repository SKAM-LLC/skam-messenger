package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Role

class SpaceManifestTest {
    private fun acct(c:Char)=c.toString().repeat(43)
    private val boss=acct('O');private val ann=acct('A');private val bob=acct('B');private val cat=acct('C')
    private val base=SpaceManifest(1,"https://app.skammessenger.com:8443","S".repeat(22),boss,1,null,"Магазин",
        listOf(Role("sales","Продавцы",0x2E9E57),Role("mgr","Менеджеры",0x3366FF)),
        listOf(Channel("general",101,"Общий",Kind.TEXT,emptyList()),Channel("sales",102,"Продажи",Kind.TEXT,listOf("sales","mgr")),
            Channel("mgr",103,"Менеджмент",Kind.TEXT,listOf("mgr")),Channel("voice",104,"Планёрка",Kind.VOICE,emptyList())),
        mapOf(ann to "sales",bob to "mgr",cat to "sales"),1_000)

    @Test fun wellFormed() { base.validate() }
    @Test fun whoSeesWhichChannel() {
        assertEquals(listOf("general","sales","voice"),base.channelsOf(ann).map { it.id })
        assertEquals(listOf("general","sales","mgr","voice"),base.channelsOf(bob).map { it.id })
        assertEquals(4,base.channelsOf(boss).size)
        assertTrue(base.channelsOf(acct('X')).isEmpty())
        assertEquals(listOf(boss,bob),base.audience(base.channels[2]))
        assertEquals(listOf(boss,ann,bob,cat),base.audience(base.channels[0]))
    }
    @Test fun rosterPlanMakesTheGroupMatch() {
        val (add,remove)=base.rosterPlan(base.channels[2],listOf(boss,ann))
        assertEquals(listOf(bob),add);assertEquals(listOf(ann),remove)
        val (none1,none2)=base.rosterPlan(base.channels[0],listOf(boss,ann,bob,cat))
        assertTrue(none1.isEmpty() && none2.isEmpty())
    }
    @Test fun revisionsFollowEachOther() {
        val h="a".repeat(64)
        val next=base.copy(revision=2,parent=h,issued=2_000)
        next.validate()
        assertTrue(base.mayBeFollowedBy(next,h))
        assertFalse(base.mayBeFollowedBy(next,"b".repeat(64)))
        assertFalse(base.mayBeFollowedBy(next.copy(revision=3),h))
        assertFalse(base.mayBeFollowedBy(next.copy(owner=ann),h))
        assertFalse(base.mayBeFollowedBy(next.copy(issued=999),h))
        assertFalse(base.mayBeFollowedBy(next.copy(space="T".repeat(22)),h))
    }
    @Test fun malformedIsRefused() {
        val bad=listOf(
            base.copy(v=3),base.copy(v=0),base.copy(server="http://x"),base.copy(space="short"),base.copy(owner="x"),base.copy(revision=0),
            base.copy(parent="a".repeat(64)),base.copy(revision=2,parent=null),base.copy(name=" "),base.copy(name=" Магазин"),
            base.copy(roles=base.roles+base.roles[0]),base.copy(roles=listOf(Role("x y","Р",0))),base.copy(roles=listOf(Role("r","Р",0x1000000))),
            base.copy(channels=emptyList()),base.copy(channels=base.channels+base.channels[0].copy(id="dup2")),
            base.copy(channels=listOf(base.channels[0].copy(roles=listOf("nobody")))),
            base.copy(members=base.members+(boss to "sales")),base.copy(members=mapOf(ann to "nobody")),
            base.copy(members=(0 until SpaceManifest.MAX_MEMBERS+1).associate { "%043d".format(it) to "sales" }),
            base.copy(name="Ма\u0007газин"))
        for(b in bad) assertThrows(b.toString().take(80),SpaceManifest.Invalid::class.java) { b.validate() }
    }
}
