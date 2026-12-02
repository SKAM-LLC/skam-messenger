package com.skammessenger.ratchet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The previews' pure rules: what a message shows in a closed app's notice, what wakes
 * nobody, and a notice line's text. The sealing itself runs on the phone (PushPreviewSelfTest). */
class PushPreviewRulesTest {
    private val peer="A".repeat(43)
    private val item=DmChatMediaItem("id","key",100,"image/jpeg")

    @Test fun lineFlattensAndCutsByCodePoints() {
        assertNull(PushPreviewRules.line(null))
        assertNull(PushPreviewRules.line("  \n\t "))
        assertEquals("одна две",PushPreviewRules.line("одна\nдве"))
        assertEquals("a b",PushPreviewRules.line("a b"))
        val long="я".repeat(200)
        val cut=PushPreviewRules.line(long)!!
        assertEquals(PushPreviewRules.MAX_TEXT+1,cut.codePointCount(0,cut.length))
        assertTrue(cut.endsWith("…"))
        // A surrogate pair is never cut in half.
        val emoji="😀".repeat(200)
        val e=PushPreviewRules.line(emoji,3)!!
        assertEquals("😀😀😀…",e)
    }

    @Test fun newMessagesShowTheirKindAndText() {
        assertEquals("text" to "привет",PushPreviewRules.of(DmChatBody.Text("привет"),0))
        assertNull(PushPreviewRules.of(DmChatBody.Text("   "),0))
        assertEquals("photo" to "подпись",PushPreviewRules.of(DmChatBody.Media(DmChatMedia("photo",listOf(item)),"подпись"),0))
        assertEquals("voice" to null,PushPreviewRules.of(DmChatBody.Media(DmChatMedia("voice",listOf(item))),0))
        assertEquals("gift" to null,PushPreviewRules.of(DmChatBody.Gift("USDT_TRON","h","addr","1"),0))
        assertEquals("reaction" to "👍",PushPreviewRules.of(DmChatBody.Reaction(DmChatTarget(peer,"m1"),"👍"),0))
        assertEquals("call" to null,PushPreviewRules.of(DmChatBody.Call("c","missed"),0))
        assertNull(PushPreviewRules.of(DmChatBody.Call("c","answered"),0))
        assertNull(PushPreviewRules.of(DmChatBody.Read(5),0))
    }

    @Test fun editsDeletionsAndControlSteps() {
        assertEquals("edit" to "новое",PushPreviewRules.of(DmChatBody.Text("новое"),2))
        assertEquals("delete" to null,PushPreviewRules.of(DmChatBody.Deleted,3))
        assertNull(PushPreviewRules.of(DmChatBody.Reaction(DmChatTarget(peer,"m1"),"👍"),1))
        assertEquals("quiet" to null,PushPreviewRules.of(DmChatBody.Remove(DmChatTarget(peer,"m1")),0))
        assertEquals("quiet" to null,PushPreviewRules.of(DmChatBody.Clear(10),0))
        assertEquals("quiet" to null,PushPreviewRules.of(DmChatBody.Pot("p","s"),0))
        for(k in listOf("text","photo","edit","delete","quiet","reaction","call"))assertTrue(k,k in PushPreviewRules.KINDS)
    }

    @Test fun whatWakesNobody() {
        assertTrue(PushPreviewRules.quiet(DmChatBody.Read(5),0))
        assertTrue(PushPreviewRules.quiet(DmChatBody.Call("c","answered"),0))
        assertTrue(PushPreviewRules.quiet(DmChatBody.Call("c","declined"),0))
        assertFalse(PushPreviewRules.quiet(DmChatBody.Call("c","missed"),0))
        assertFalse(PushPreviewRules.quiet(DmChatBody.Text("x"),0))
        assertFalse(PushPreviewRules.quiet(DmChatBody.Read(5),1))
    }
}
