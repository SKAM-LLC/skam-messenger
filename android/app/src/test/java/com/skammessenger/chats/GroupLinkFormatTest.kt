package com.skammessenger.chats

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The invite link format against vectors made by server/group-link-format.js. */
class GroupLinkFormatTest {
    private val zero="A".repeat(43)
    private val server="https://app.skammessenger.com:8443"
    private fun hex(s:String)=ByteArray(s.length/2) { s.substring(it*2,it*2+2).toInt(16).toByte() }

    @Test fun derivationsMatchTheServer() {
        assertEquals("4QrzSBpL-qNjZoJRMyfSGQ",GroupLinkFormat.linkId(zero))
        assertArrayEquals(hex("826246c0df96f800590e238b71072c8caea5daacf856c781d55a2939f6db0721"),GroupLinkFormat.seed(zero))
        val other="abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ"
        assertEquals("qdJURWj6PJJyDHLW4RozHg",GroupLinkFormat.linkId(other))
        assertArrayEquals(hex("28efb609de8548f199bd09f43392e4e5f2d5c6f3e0fc30ea9424c9b89e39a7fc"),GroupLinkFormat.seed(other))
    }
    @Test fun requestBytesMatchTheServer() = assertEquals(
        "SKAM-group-join-request-v2:{\"v\":2,\"server\":\"https://app.skammessenger.com:8443\",\"linkId\":\"4QrzSBpL-qNjZoJRMyfSGQ\",\"account\":\"${"B".repeat(43)}\",\"requestId\":\"${"C".repeat(22)}\",\"issued\":\"2026-10-21T12:00:00Z\"}",
        String(GroupLinkFormat.requestBytes(server,"4QrzSBpL-qNjZoJRMyfSGQ","B".repeat(43),"C".repeat(22),"2026-10-21T12:00:00Z"),Charsets.UTF_8))
    @Test fun linksOfThisServerOnly() {
        val url=GroupLinkFormat.url(server,zero)
        assertEquals("$server/g/#$zero",url)
        assertEquals(zero,GroupLinkFormat.token("  $url ",server))
        assertEquals(zero,GroupLinkFormat.token("Вступай: $url!",server))
        assertNull(GroupLinkFormat.token(url,"https://app.skammessenger.com"))
        assertNull(GroupLinkFormat.token("https://evil.example/g/#$zero",server))
        assertNull(GroupLinkFormat.token("$server/g/#${zero}A",server))
        assertNull(GroupLinkFormat.token("$server/g/#"+"B".repeat(43),server))
        assertEquals(zero,GroupLinkFormat.find("x $url",server)!!.second)
        assertEquals(2,GroupLinkFormat.find("x $url",server)!!.first.first)
    }
    @Test fun approvalBytesMatchTheServer() {
        val text="{\"v\":2,\"server\":\"https://app.skammessenger.com:8443\",\"group\":7,\"account\":\"${"B".repeat(43)}\",\"requestId\":\"${"C".repeat(22)}\",\"admin\":{\"account\":\"${"D".repeat(43)}\",\"device\":\"${"E".repeat(22)}\",\"epoch\":3},\"issued\":\"2026-10-21T12:00:00Z\"}"
        assertEquals(text,String(GroupLinkFormat.approvalBytes(server,7,"B".repeat(43),"C".repeat(22),"D".repeat(43),"E".repeat(22),3,"2026-10-21T12:00:00Z"),Charsets.UTF_8))
        assertEquals(7L,GroupLinkFormat.parseApproval(text)!!.group)
        assertNull("not canonical",GroupLinkFormat.parseApproval(text.replace("\"group\":7,","\"group\": 7,")))
        assertNull(GroupLinkFormat.parseApproval(text.replace("\"v\":2,","")))
    }
    @Test fun isoIsWholeSecondsUtc() = assertEquals("2026-10-21T12:00:00Z",GroupLinkFormat.iso(1792584000999L))
}
