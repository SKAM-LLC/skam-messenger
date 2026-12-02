package com.skammessenger.ratchet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** The pin control - {"type":"pin","target":{author,logicalId},"pinned":bool} -
 * read back to the same canonical bytes, refused in any other shape. */
class DmChatPinTest {
    private val from="M9SnsE4TquTqaY3RV7ajw4G5WXaeZS4ipPavQI7nh5w";private val to="e4Qk49SKn6Xx1liu5iBq8vzAb2lIN_Vzt18g2iHOjmo"
    private val logical="H9NMLihOCxXWeMRUTzTDMQ"
    private fun message(on:Boolean)=DmChatMessage("https://qa.invalid",from,to,"AAAAAAAAAAAAAAAAAAAAAA",0,1791115200000L,
        DmChatBody.Pin(DmChatTarget(to,logical),on),2)
    private fun text(on:Boolean)=String(DmChatContent.messageBytes(message(on)),Charsets.UTF_8)

    @Test fun aPinReadsBackToTheSameBytes() {
        for(on in listOf(true,false)) {
            val bytes=DmChatContent.messageBytes(message(on))
            val parsed=DmChatContent.parseMessage(bytes)
            assertEquals(DmChatBody.Pin(DmChatTarget(to,logical),on),parsed.body)
            assertArrayEquals(bytes,DmChatContent.messageBytes(parsed))
            assertEquals(true,text(on).contains("\"content\":{\"type\":\"pin\",\"target\":{\"author\":\"$to\",\"logicalId\":\"$logical\"},\"pinned\":$on}"))
        }
    }
    @Test fun anyOtherShapeIsRefused() {
        val good=text(true)
        val refused=listOf(good.replace(",\"pinned\":true",""),good.replace("\"pinned\":true","\"pinned\":\"true\""),
            good.replace("\"pinned\":true","\"pinned\":1"),good.replace("\"revision\":0","\"revision\":1"),
            good.replace("\"pinned\":true","\"pinned\":true,\"emoji\":\"x\""),good.replace("\"author\":\"$to\"","\"author\":\"AAAA\""))
        for(m in refused) {
            check(m!=good)
            try { DmChatContent.parseMessage(m.toByteArray(Charsets.UTF_8));fail("accepted $m") } catch(_:DmChatContentException) {}
        }
    }
}
