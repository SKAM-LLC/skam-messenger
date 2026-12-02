package com.skammessenger.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.skammessenger.spaces.SpaceManifest.Category
import com.skammessenger.spaces.SpaceManifest.Channel
import com.skammessenger.spaces.SpaceManifest.Kind
import com.skammessenger.spaces.SpaceManifest.Level
import com.skammessenger.spaces.SpaceManifest.Perm
import com.skammessenger.spaces.SpaceManifest.Role

/** Version 2: categories, each role's word per channel or category, the roles' rights; version 1 bytes kept. */
class SpaceManifestV2Test {
    private fun acct(c:Char)=c.toString().repeat(43)
    private val boss=acct('O');private val ann=acct('A');private val bob=acct('B');private val cat=acct('C')
    private val v1=SpaceManifest(1,"https://app.skammessenger.com:8443","S".repeat(22),boss,2,"a".repeat(64),"Магазин \"Север\"",
        listOf(Role("sales","Продавцы",0x2E9E57),Role("mgr","Менеджеры",0x3366FF)),
        listOf(Channel("general",101,"Общий",Kind.TEXT,emptyList()),Channel("voice",104,"Планёрка",Kind.VOICE,listOf("mgr","sales"))),
        mapOf(bob to "mgr",ann to "sales"),1_000)
    private val v2=SpaceManifest(2,"https://app.skammessenger.com:8443","S".repeat(22),boss,1,null,"Студия",
        listOf(Role("admin","Админ",0x7FD6D2,Perm.ALL),
            Role("staff","Сотрудник",0x97C7B1,Perm.DEFAULT,mapOf("news" to Level.READ,"design" to Level.HIDE,"plan" to Level.READ)),
            Role("look","Наблюдатель",0xB4B4BB,0,mapOf("general" to Level.READ,"news" to Level.READ,"plan" to Level.READ,"design" to Level.HIDE))),
        listOf(Channel("general",201,"общий",Kind.TEXT,emptyList(),"gen"),Channel("news",202,"анонсы",Kind.TEXT,emptyList(),"gen"),
            Channel("plan",203,"Планёрка",Kind.VOICE,emptyList(),"gen"),Channel("maket",204,"макеты",Kind.TEXT,emptyList(),"design"),
            Channel("top",205,"Сверху",Kind.TEXT,emptyList())),
        mapOf(ann to "admin",bob to "staff",cat to "look"),2_000,
        listOf(Category("gen","Общее"),Category("design","Дизайн")))

    @Test fun versionOneBytesAreKept() {
        val golden="{\"channels\":[{\"group\":101,\"id\":\"general\",\"kind\":\"text\",\"name\":\"Общий\",\"roles\":[]},{\"group\":104,\"id\":\"voice\",\"kind\":\"voice\",\"name\":\"Планёрка\",\"roles\":[\"mgr\",\"sales\"]}],\"issued\":1000,\"members\":{\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\":\"sales\",\"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB\":\"mgr\"},\"name\":\"Магазин \\\"Север\\\"\",\"owner\":\"OOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOO\",\"parent\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"revision\":2,\"roles\":[{\"color\":3055191,\"id\":\"sales\",\"name\":\"Продавцы\"},{\"color\":3368703,\"id\":\"mgr\",\"name\":\"Менеджеры\"}],\"server\":\"https://app.skammessenger.com:8443\",\"space\":\"SSSSSSSSSSSSSSSSSSSSSS\",\"v\":1}"
        assertEquals(golden,SpaceManifestWire.encode(v1))
        assertFalse(v1.needsV2())
    }
    @Test fun versionTwoIsCanonical() {
        val text=SpaceManifestWire.encode(v2)
        assertTrue(text.startsWith("{\"categories\":[{\"id\":\"gen\",\"name\":\"Общее\"},{\"id\":\"design\",\"name\":\"Дизайн\"}],\"channels\":[{\"category\":\"gen\",\"group\":201,"))
        assertTrue(text.contains("{\"category\":null,\"group\":205,"))
        assertTrue(text.contains("{\"access\":{\"design\":\"hide\",\"news\":\"read\",\"plan\":\"read\"},\"color\":9947057,\"id\":\"staff\",\"name\":\"Сотрудник\",\"perms\":3}"))
        assertTrue(text.endsWith(",\"v\":2}"))
        assertTrue(v2.needsV2())
    }
    @Test fun levelsByChannelThenCategory() {
        val general=v2.channels[0];val news=v2.channels[1];val plan=v2.channels[2];val maket=v2.channels[3];val top=v2.channels[4]
        assertEquals(Level.WRITE,v2.levelOf(boss,maket))
        assertEquals(Level.WRITE,v2.levelOf(ann,news))
        assertEquals(Level.READ,v2.levelOf(bob,news))
        assertEquals(Level.WRITE,v2.levelOf(bob,general))
        assertEquals(Level.READ,v2.levelOf(bob,plan))
        assertEquals("a whole category hidden",Level.HIDE,v2.levelOf(bob,maket))
        assertEquals(Level.READ,v2.levelOf(cat,general))
        assertEquals(Level.WRITE,v2.levelOf(cat,top))
        assertEquals(Level.HIDE,v2.levelOf(acct('X'),general))
        assertEquals(listOf("general","news","plan","top"),v2.channelsOf(bob).map { it.id })
        assertEquals(listOf(boss,ann),v2.audience(maket))
        assertEquals(listOf("general","news","plan","top"),v2.general().map { it.id })
        // A channel's own word beats its category's.
        val open=v2.copy(roles=v2.roles.map { if(it.id=="staff")it.copy(access=it.access+("maket" to Level.WRITE)) else it })
        assertEquals(Level.WRITE,open.levelOf(bob,maket))
    }
    @Test fun rights() {
        assertTrue(v2.may(boss,Perm.ROLES))
        assertTrue(v2.may(ann,Perm.DELETE_ANY or Perm.GIVE_FLOOR))
        assertTrue(v2.may(bob,Perm.EDIT_OWN))
        assertFalse(v2.may(bob,Perm.DELETE_ANY))
        assertFalse(v2.may(cat,Perm.EDIT_OWN))
        assertFalse(v2.may(acct('X'),Perm.EDIT_OWN))
    }
    @Test fun malformedIsRefused() {
        val bad=listOf(
            v1.copy(categories=v2.categories),
            v1.copy(roles=v1.roles.map { it.copy(perms=0) }),
            v2.copy(categories=v2.categories+v2.categories[0]),
            v2.copy(categories=listOf(Category("x y","Р"))),
            v2.copy(categories=listOf(Category("gen","Общее"),Category("general","Тот же id, что у канала")),
                roles=v2.roles.map { it.copy(access=emptyMap()) }),
            v2.copy(channels=v2.channels.map { it.copy(category="nowhere") }),
            v2.copy(roles=v2.roles.map { it.copy(perms=Perm.ALL+1) }),
            v2.copy(roles=v2.roles.map { it.copy(access=mapOf("nowhere" to Level.READ)) }),
            v2.copy(categories=(0..SpaceManifest.MAX_CATEGORIES).map { Category("c$it","Р$it") },channels=v2.channels.map { it.copy(category=null) },
                roles=v2.roles.map { it.copy(access=emptyMap()) }))
        for(b in bad) assertThrows(b.toString().take(80),SpaceManifest.Invalid::class.java) { b.validate() }
    }
}
