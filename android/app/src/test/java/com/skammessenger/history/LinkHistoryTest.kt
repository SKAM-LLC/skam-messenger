package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The QR transfer's archive lines (LinkHistory): rows, the groups' name documents and the contacts read back as what they are. */
class LinkHistoryTest {
    private val peer="A".repeat(42)+"E"

    @Test fun aGroupsDocumentAndAContactComeBackAsThemselves() {
        val info=LinkHistory.extra(LinkHistory.infoLine(7L,byteArrayOf(1,2,3)))
        assertTrue(info is LinkHistory.Info)
        assertEquals(7L,(info as LinkHistory.Info).group);assertArrayEquals(byteArrayOf(1,2,3),info.document)
        val contact=LinkHistory.extra(LinkHistory.contactLine(peer,"Мама"))
        assertTrue(contact is LinkHistory.Contact)
        assertEquals(peer,(contact as LinkHistory.Contact).peer);assertEquals("Мама",contact.nickname)
        assertNull("not a row",LinkHistory.row(LinkHistory.infoLine(7L,byteArrayOf(1))))
        assertNull("not a row",LinkHistory.row(LinkHistory.contactLine(peer,"")))
    }

    @Test fun aRowIsNoExtraAndBadLinesAreNothing() {
        val row="""{"c":"dm:$peer","l":"$peer:x","r":1,"t":5,"b":"AQI"}"""
        assertNull(LinkHistory.extra(row))
        val r=LinkHistory.row(row)!!
        assertEquals("dm:$peer",r.chat);assertArrayEquals(byteArrayOf(1,2),r.body)
        assertNull("an account id of the wrong shape",LinkHistory.extra("""{"ct":"short","nk":""}"""))
        assertNull("an empty document",LinkHistory.extra("""{"gi":1,"d":""}"""))
        assertNull(LinkHistory.extra("not json"));assertNull(LinkHistory.row("not json"))
        assertEquals(64,(LinkHistory.extra(LinkHistory.contactLine(peer,"x".repeat(100))) as LinkHistory.Contact).nickname.length)
    }
}
