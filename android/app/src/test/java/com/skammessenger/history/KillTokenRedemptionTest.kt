package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** The POST /duress-delete body is the server's canonical redemption
 * (public/js/kill-token-protocol.js redemptionBytes: {"v":1,"account":…,"tokens":[…]}, base64url without padding). */
class KillTokenRedemptionTest {
    private val scope = HistoryAccount("https://a.example", "A".repeat(43))
    private val life = "A".repeat(22)
    private fun candidate(rev: Long, request: Byte, token: Byte) = KillPoolCandidate.fromJournal(scope, life, rev,
        KillTokenWire.id(ByteArray(16) { request }), ByteArray(32) { token })
    private val b64 = java.util.Base64.getUrlEncoder().withoutPadding()

    @Test fun oneAndTwoCandidatesMakeTheCanonicalBody() {
        candidate(1, 1, 7).use { active ->
            val one = KillTokenRedemption.of(listOf(active))!!
            assertEquals("https://a.example", one.origin)
            val account = b64.encodeToString(ByteArray(32))
            assertEquals("{\"v\":1,\"account\":\"$account\",\"tokens\":[\"${b64.encodeToString(ByteArray(32) { 7 })}\"]}",
                String(one.bytes(), Charsets.US_ASCII))
            candidate(2, 2, 9).use { pending ->
                val two = KillTokenRedemption.of(listOf(active, pending))!!
                assertEquals("{\"v\":1,\"account\":\"$account\",\"tokens\":[\"${b64.encodeToString(ByteArray(32) { 7 })}\",\"${b64.encodeToString(ByteArray(32) { 9 })}\"]}",
                    String(two.bytes(), Charsets.US_ASCII))
                assertTrue(two.bytes().size <= 256)
            }
        }
        assertNull(KillTokenRedemption.of(emptyList()))
    }
}
