package com.skammessenger.ratchet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** {"type":"ttl","seconds":N} with N one of off / a day / a week /
 * a month, read back to the same canonical bytes, refused in any other shape. */
class DmChatTtlTest {
    private val from="M9SnsE4TquTqaY3RV7ajw4G5WXaeZS4ipPavQI7nh5w";private val to="e4Qk49SKn6Xx1liu5iBq8vzAb2lIN_Vzt18g2iHOjmo"
    private fun message(seconds:Long)=DmChatMessage("https://qa.invalid",from,to,"AAAAAAAAAAAAAAAAAAAAAA",0,1791115200000L,DmChatBody.Ttl(seconds),2)
    private fun text(seconds:Long)=String(DmChatContent.messageBytes(message(seconds)),Charsets.UTF_8)

    @Test fun everyChoiceReadsBackToTheSameBytes() {
        for(s in DmChatContent.TTL_CHOICES) {
            val bytes=DmChatContent.messageBytes(message(s))
            val parsed=DmChatContent.parseMessage(bytes)
            assertEquals(DmChatBody.Ttl(s),parsed.body)
            assertArrayEquals(bytes,DmChatContent.messageBytes(parsed))
            assertEquals(true,text(s).contains("\"content\":{\"type\":\"ttl\",\"seconds\":$s}"))
        }
    }
    @Test fun anyOtherTimeOrShapeIsRefused() {
        try { DmChatContent.messageBytes(message(3600));fail("an hour is not a choice") } catch(_:DmChatContentException) {}
        val good=text(86_400)
        val refused=listOf(good.replace("\"seconds\":86400","\"seconds\":3600"),good.replace("\"seconds\":86400","\"seconds\":\"86400\""),
            good.replace("\"seconds\":86400","\"seconds\":-1"),good.replace(",\"seconds\":86400",""),
            good.replace("\"seconds\":86400","\"seconds\":86400,\"emoji\":\"x\""),good.replace("\"revision\":0","\"revision\":1"))
        for(m in refused) {
            check(m!=good)
            try { DmChatContent.parseMessage(m.toByteArray(Charsets.UTF_8));fail("accepted $m") } catch(_:DmChatContentException) {}
        }
    }
}
