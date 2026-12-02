package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.SpaceManifest.Category
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Perm
import com.skammessenger.spaces.SpaceManifest.Role

/** The native screens' changes to a space's document: who sees what stays unless that is the change. */
class SpaceEditTest {
    private fun acct(c:Char)=c.toString().repeat(43)
    private val boss=acct('O');private val ann=acct('A');private val bob=acct('B')
    private val v1=SpaceManifest(1,"https://app.skammessenger.com:8443","S".repeat(22),boss,3,"a".repeat(64),"Студия",
        listOf(Role("staff","Сотрудник",0x97C7B1),Role("mgr","Менеджер",0x8DB4FF)),
        listOf(Channel("general",101,"общий",Kind.TEXT,emptyList()),Channel("deals",102,"сделки",Kind.TEXT,listOf("mgr"))),
        mapOf(ann to "mgr",bob to "staff"),1_000)
    private fun levels(m:SpaceManifest,account:String)=m.channels.associate { it.id to m.levelOf(account,it) }

    @Test fun freshIdsNeverRepeat() {
        assertEquals("c1",SpaceEdit.freshId(v1,"c",1))
        val taken=SpaceEdit.addCategory(v1,"c1","Р")
        assertEquals("c2",SpaceEdit.freshId(taken,"c",1))
    }
    @Test fun aFoldAndAChannelInIt() {
        var m=SpaceEdit.addCategory(v1,"sales","Продажи")
        m=SpaceEdit.addChannel(m,Channel("plan",103,"план-дня",Kind.TEXT,emptyList(),"sales"),hiddenFor=setOf("staff"))
        m=m.copy(v=SpaceManifest.VERSION).validate()
        assertEquals(Level.HIDE,m.levelOf(bob,m.channels[2]))
        assertEquals(Level.WRITE,m.levelOf(ann,m.channels[2]))
        assertTrue(m.needsV2())
    }
    @Test fun aClosedChannelGetsOwnWordsWhenOneRoleChanges() {
        val m=SpaceEdit.setLevel(v1,"mgr","deals",Level.READ)
        assertTrue(m.channels[1].roles.isEmpty())
        assertEquals(Level.READ,m.levelOf(ann,m.channels[1]))
        assertEquals("staff still does not see it",Level.HIDE,m.levelOf(bob,m.channels[1]))
    }
    @Test fun aHiddenFoldHidesItsChannelsAndMovingOrRemovingKeepsWhoSees() {
        var m=SpaceEdit.addCategory(v1,"gen","Общее").copy(v=2)
        m=SpaceEdit.moveChannel(m,"general","gen")
        m=SpaceEdit.addChannel(m,Channel("news",103,"анонсы",Kind.TEXT,emptyList(),"gen"))
        m=SpaceEdit.setLevel(m,"staff","news",Level.READ)
        m=SpaceEdit.setLevel(m,"staff","gen",Level.HIDE)
        assertFalse("the channel's own word went with the fold hidden","news" in m.role("staff")!!.access)
        assertEquals(Level.HIDE,m.levelOf(bob,m.channels.first { it.id=="news" }))
        val before=levels(m,bob)
        val moved=SpaceEdit.moveChannel(m,"news",null)
        assertEquals(before,levels(moved,bob))
        val gone=SpaceEdit.removeCategory(m,"gen")
        assertEquals(before,levels(gone,bob))
        assertTrue(gone.categories.isEmpty() && gone.channels.all { it.category==null })
        assertFalse(SpaceEdit.reachesEveryone(gone))
        assertTrue(SpaceEdit.reachesEveryone(SpaceEdit.setLevel(gone,"staff","general",Level.READ)))
    }
    @Test fun aRoleGoneLeavesItsPeopleWithAnotherAndClosedChannelsClosed() {
        val m=SpaceEdit.removeRole(v1,"mgr","staff")
        assertEquals(mapOf(ann to "staff",bob to "staff"),m.members)
        assertEquals(listOf("staff"),m.roles.map { it.id })
        assertEquals("open only to the role that went: nobody else sees it",Level.HIDE,m.levelOf(ann,m.channels[1]))
        m.copy(v=2).validate()
    }
    @Test fun permsAndPeople() {
        var m=SpaceEdit.setPerm(v1,"mgr",Perm.DELETE_ANY,true)
        assertTrue(m.may(ann,Perm.DELETE_ANY))
        m=SpaceEdit.setPerm(m,"mgr",Perm.EDIT_OWN,false)
        assertEquals(Perm.DELETE_OWN or Perm.DELETE_ANY,m.role("mgr")!!.perms)
        m=SpaceEdit.addMembers(m,listOf(boss,ann,acct('C')),"staff")
        assertEquals("the owner and members already in are left as they are",mapOf(ann to "mgr",bob to "staff",acct('C') to "staff"),m.members)
        assertEquals(m,SpaceEdit.setMember(m,boss,"staff"))
        assertFalse(acct('C') in SpaceEdit.removeMember(m,acct('C')).members)
    }
}
