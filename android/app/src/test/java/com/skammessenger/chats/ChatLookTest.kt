package com.skammessenger.chats

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** «Оформление чатов» kept natively: the page's colours and text size, its reset with undo. */
class ChatLookTest {
    private class Mem:ChatLook.Store {
        val map=HashMap<String,String>()
        override fun get(key:String)=map[key]
        override fun put(color:String,scale:String):Boolean { map["color"]=color;map["scale"]=scale;return true }
    }
    private lateinit var store:Mem
    @Before fun fresh() { store=Mem();ChatLook.forgetUndo() }

    @Test fun nothingKeptIsTheThemesLookAtItsSize() {
        assertEquals(ChatLook.Look("default",1.0),ChatLook.read(store))
        val look=ChatLook.chatLook(store)
        assertEquals("",look.getString("color"));assertEquals("default",look.getString("background"));assertEquals(1.0,look.getDouble("scale"),0.0)
    }
    @Test fun aChangeKeepsAKnownColourAndAClampedSize() {
        assertTrue(ChatLook.change(store,JSONObject().put("color","green")))
        assertTrue(ChatLook.change(store,JSONObject().put("scale",2.37)))
        assertEquals(ChatLook.Look("green",2.0),ChatLook.read(store))
        assertEquals("#245548",ChatLook.chatLook(store).getString("color"))
        assertTrue(ChatLook.change(store,JSONObject().put("scale",0.2)))
        assertEquals(0.7,ChatLook.read(store).scale,0.0)
    }
    @Test fun nothingValidAskedIsNotASuccess() {
        assertFalse(ChatLook.change(store,JSONObject()))
        assertFalse(ChatLook.change(store,JSONObject().put("color","matrix")))
        assertTrue(store.map.isEmpty())
    }
    @Test fun aBrokenKeptValueReadsAsTheDefault() {
        store.map["color"]="pink";store.map["scale"]="big"
        assertEquals(ChatLook.Look("default",1.0),ChatLook.read(store))
    }
    @Test fun theResetCanBeUndoneOnceWithinItsTime() {
        ChatLook.change(store,JSONObject().put("color","purple").put("scale",1.4))
        assertTrue(ChatLook.reset(store,now=1_000))
        assertEquals(ChatLook.Look(),ChatLook.read(store))
        assertFalse("a second reset while the first can be undone",ChatLook.reset(store,now=2_000))
        assertTrue(ChatLook.undo(store,now=5_000))
        assertEquals(ChatLook.Look("purple",1.4),ChatLook.read(store))
        assertFalse("once",ChatLook.undo(store,now=5_100))
    }
    @Test fun anUndoTooLateOrAfterALockKeepsTheReset() {
        ChatLook.change(store,JSONObject().put("color","blue"))
        ChatLook.reset(store,now=0);assertFalse(ChatLook.undo(store,now=6_500))
        ChatLook.change(store,JSONObject().put("color","blue"))
        ChatLook.reset(store,now=10_000);ChatLook.forgetUndo();assertFalse(ChatLook.undo(store,now=10_100))
        assertEquals("default",ChatLook.read(store).color)
    }
    @Test fun thePagesLookIsKeptForAStartWithoutIt() {
        ChatLook.keepFromPage(store,JSONObject().put("color","terracotta").put("scale",1.2).put("background","default"))
        assertEquals(ChatLook.Look("terracotta",1.2),ChatLook.read(store))
        ChatLook.keepFromChat(store,JSONObject().put("color","#244965").put("scale",1.1))
        assertEquals(ChatLook.Look("blue",1.1),ChatLook.read(store))
        ChatLook.keepFromChat(store,JSONObject().put("color","").put("scale",1.0))
        assertEquals(ChatLook.Look("default",1.0),ChatLook.read(store))
        // An answer it does not know changes nothing.
        ChatLook.keepFromChat(store,JSONObject().put("color","#123456").put("scale",1.5))
        ChatLook.keepFromPage(store,null)
        assertEquals(ChatLook.Look("default",1.0),ChatLook.read(store))
    }
}
