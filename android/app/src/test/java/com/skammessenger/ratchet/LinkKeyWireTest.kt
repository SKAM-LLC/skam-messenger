package com.skammessenger.ratchet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Links without the internet (stage 1 step 2b): the link key half control is written in one spelling and read only in it. */
class LinkKeyWireTest {
    private val alice="A".repeat(42)+"E"
    private val bob="B".repeat(42)+"Q"
    private val dev1="d".repeat(21)+"A"
    private val dev2="e".repeat(21)+"g"
    private val half="h".repeat(42)+"w"
    private val server="https://127.0.0.1:18152"
    private fun control()=LinkKeyWire.Control(server,SenderDevice(alice,dev1,7),bob,dev2,half)
    private fun refused(text:String) {
        try { LinkKeyWire.parse(text.toByteArray(Charsets.UTF_8));fail("accepted: $text") } catch(_:LinkKeyWire.Invalid) {}
    }

    @Test fun roundTrip() {
        val bytes=LinkKeyWire.control(control())
        val text=String(bytes,Charsets.UTF_8)
        assertEquals("{\"t\":\"link-key\",\"v\":1,\"server\":\"$server\",\"from\":{\"account\":\"$alice\",\"device\":\"$dev1\",\"epoch\":7},"+
            "\"to\":{\"account\":\"$bob\",\"device\":\"$dev2\"},\"half\":\"$half\"}",text)
        val c=LinkKeyWire.parse(bytes)
        assertEquals(alice,c.from.account);assertEquals(dev1,c.from.device);assertEquals(7L,c.from.epoch)
        assertEquals(bob,c.toAccount);assertEquals(dev2,c.toDevice);assertEquals(half,c.half);assertEquals(server,c.server)
        assertTrue(bytes.size<=LinkKeyWire.MAX_BYTES)
    }

    @Test fun anyOtherSpellingIsRefused() {
        val good=String(LinkKeyWire.control(control()),Charsets.UTF_8)
        refused(good.replace("{\"t\":\"link-key\",\"v\":1,","{\"v\":1,\"t\":\"link-key\","))
        refused(good.replace("\"v\":1","\"v\":2"))
        refused(good.replace("\"device\":\"$dev2\"}","\"device\":\"$dev2\",\"x\":1}"))
        refused(good.dropLast(1)+",\"extra\":true}")
        refused(good+" ")
        refused(good.replace(half,"h".repeat(42)+"x"))
        refused(good.replace(dev1,"d".repeat(21)+"B"))
        refused(good.replace("\"epoch\":7","\"epoch\":0"))
        refused(good.replace("\"epoch\":7","\"epoch\":7.0"))
        refused(good.replace(server,"http://127.0.0.1:18152"))
        refused("")
        refused("[]")
    }

    /** Version 2: the sender's way goes with the half, last, and only a known way is read. */
    @Test fun theSendersWayRoundTripsInVersionTwo() {
        val bytes=LinkKeyWire.control(LinkKeyWire.Control(server,SenderDevice(alice,dev1,7),bob,dev2,half,"bluetooth"))
        val text=String(bytes,Charsets.UTF_8)
        assertTrue(text.startsWith("{\"t\":\"link-key\",\"v\":2,") && text.endsWith(",\"half\":\"$half\",\"mode\":\"bluetooth\"}"))
        assertEquals("bluetooth",LinkKeyWire.parse(bytes).mode)
        refused(text.replace("\"bluetooth\"","\"radio\""))
        refused(text.replace("\"v\":2","\"v\":1"))
        refused(String(LinkKeyWire.control(control()),Charsets.UTF_8).replace("\"v\":1","\"v\":2"))
        assertEquals(null,LinkKeyWire.parse(LinkKeyWire.control(control())).mode)
    }
    @Test fun aHalfToTheSameAccountIsRefused() {
        try { LinkKeyWire.control(LinkKeyWire.Control(server,SenderDevice(alice,dev1,7),alice,dev2,half));fail() } catch(_:LinkKeyWire.Invalid) {}
    }
}
