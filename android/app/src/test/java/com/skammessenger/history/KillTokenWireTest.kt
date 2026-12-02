package com.skammessenger.history

import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class KillTokenWireTest {
    @Test fun registrationMatchesAllThreeSharedVectors() {
        assertRegistration(0, HASH1, REQUEST1, FIRST)
        assertRegistration(1, HASH2, REQUEST2, ROTATE)
        assertRegistration(2, HASH3, REQUEST3, THIRD)
        assertEquals(FIRST_SHA256, sha256(utf8(FIRST)))
        assertEquals(ROTATE_SHA256, sha256(utf8(ROTATE)))
        assertEquals(THIRD_SHA256, sha256(utf8(THIRD)))
    }

    @Test fun foreignScopesAreWellFormedAndPreserveExactFixtureBytes() {
        KillTokenWire.validateScope("https://other.example", ACCOUNT, INCARNATION)
        KillTokenWire.validateScope(SERVER, ACCOUNT, OTHER_INCARNATION)
        KillTokenWire.validateScope(SERVER, OTHER_ACCOUNT, INCARNATION)
        assertArrayEquals(utf8(FOREIGN_SERVER), registration(
            server = "https://other.example", requestId = FOREIGN_SERVER_REQUEST))
        assertArrayEquals(utf8(FOREIGN_INCARNATION), registration(
            incarnation = OTHER_INCARNATION, requestId = FOREIGN_INCARNATION_REQUEST))
        assertArrayEquals(utf8(OTHER_ACCOUNT_REGISTRATION), registration(
            account = OTHER_ACCOUNT, hash = OTHER_ACCOUNT_HASH, requestId = OTHER_ACCOUNT_REQUEST))
    }

    @Test fun hashMatchesSharedVectorsAndBindsTheAccountWithoutChangingTokens() {
        listOf(HASH1, HASH2, HASH3).forEachIndexed { index, expected ->
            val token = publicToken(index + 1)
            val original = token.copyOf()
            try {
                assertEquals(expected, KillTokenWire.hash(ACCOUNT, token))
                assertArrayEquals(original, token)
            } finally {
                token.fill(0)
                original.fill(0)
            }
        }
        val token = publicToken(1)
        try { assertEquals(OTHER_ACCOUNT_HASH, KillTokenWire.hash(OTHER_ACCOUNT, token)) }
        finally { token.fill(0) }
    }

    @Test fun publicHashInputFixtureUsesDomainThenDecodedKeyThenRawToken() {
        val token = publicToken(1)
        try {
            val input = utf8("SKAM-kill-token-hash-v1:") + Base64.getUrlDecoder().decode(ACCOUNT) + token
            try {
                assertArrayEquals(hex(HASH_INPUT1), input)
                assertEquals(HASH1, sha256(input))
                assertEquals(HASH1, KillTokenWire.hash(ACCOUNT, token))
            } finally { input.fill(0) }
        } finally { token.fill(0) }
    }

    @Test fun hashRejectsEveryWrongTokenSizeWithoutMutatingInput() {
        for (size in listOf(0, 1, 16, 31, 33, 64, 1024)) {
            val token = ByteArray(size) { 0x5a }
            invalid { KillTokenWire.hash(ACCOUNT, token) }
            assertArrayEquals(ByteArray(size) { 0x5a }, token)
        }
    }

    @Test fun idMatchesSharedPublicIdsWithoutPaddingOrInputMutation() {
        for (expected in listOf(INCARNATION, REQUEST1, REQUEST2, REQUEST3, OTHER_INCARNATION,
            FOREIGN_SERVER_REQUEST, FOREIGN_INCARNATION_REQUEST, OTHER_ACCOUNT_REQUEST)) {
            val bytes = Base64.getUrlDecoder().decode(expected)
            val original = bytes.copyOf()
            assertEquals(expected, KillTokenWire.id(bytes))
            assertArrayEquals(original, bytes)
        }
    }

    @Test fun idMatchesIndependentJvmCodecAcrossEveryByteValue() {
        for (value in 0..255) {
            val bytes = ByteArray(16) { index -> (value + index * 17).toByte() }
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), KillTokenWire.id(bytes))
        }
        assertEquals("AAAAAAAAAAAAAAAAAAAAAA", KillTokenWire.id(ByteArray(16)))
        assertEquals("_____________________w", KillTokenWire.id(ByteArray(16) { -1 }))
    }

    @Test fun idRejectsNon16ByteInputsIncludingTokens() {
        for (size in listOf(0, 1, 15, 17, 31, 32, 33, 1024)) {
            invalid { KillTokenWire.id(ByteArray(size)) }
        }
    }

    @Test fun accountPaddingBitsAreCanonicalInEveryEntryPoint() {
        val token = publicToken(1)
        try {
            ALPHABET.forEachIndexed { index, last ->
                val account = ACCOUNT.dropLast(1) + last
                if (index % 4 == 0) {
                    KillTokenWire.validateScope(SERVER, account, INCARNATION)
                    registration(account = account)
                    val input = utf8("SKAM-kill-token-hash-v1:") + Base64.getUrlDecoder().decode(account) + token
                    try { assertEquals(sha256(input), KillTokenWire.hash(account, token)) }
                    finally { input.fill(0) }
                } else {
                    invalid { KillTokenWire.validateScope(SERVER, account, INCARNATION) }
                    invalid { registration(account = account) }
                    invalid { KillTokenWire.hash(account, token) }
                }
            }
        } finally { token.fill(0) }
    }

    @Test fun idPaddingBitsAreCanonicalForIncarnationAndRequestId() {
        ALPHABET.forEachIndexed { index, last ->
            val id = INCARNATION.dropLast(1) + last
            if (index % 16 == 0) {
                KillTokenWire.validateScope(SERVER, ACCOUNT, id)
                KillTokenWire.validateState(1, HASH1, id)
                registration(incarnation = id, requestId = id)
            } else {
                invalid { KillTokenWire.validateScope(SERVER, ACCOUNT, id) }
                invalid { KillTokenWire.validateState(1, HASH1, id) }
                invalid { registration(incarnation = id) }
                invalid { registration(requestId = id) }
            }
        }
    }

    @Test fun malformedAccountsAreNeverTrimmedPaddedOrNormalized() {
        val malformed = listOf("", ACCOUNT.dropLast(1), ACCOUNT + "A", ACCOUNT + "=",
            ACCOUNT.replace('-', '+'), "/" + ACCOUNT.drop(1), " $ACCOUNT", "$ACCOUNT\n",
            "$ACCOUNT\r\n", "$ACCOUNT\u0000", "\u0430" + ACCOUNT.drop(1), "\uD800" + ACCOUNT.drop(1),
            "\"" + ACCOUNT.drop(1), "\\" + ACCOUNT.drop(1))
        val token = publicToken(1)
        try {
            for (account in malformed) {
                invalid { KillTokenWire.validateScope(SERVER, account, INCARNATION) }
                invalid { registration(account = account) }
                invalid { KillTokenWire.hash(account, token) }
            }
        } finally { token.fill(0) }
    }

    @Test fun malformedIdsAreRejectedByScopeStateAndRegistration() {
        for (id in listOf("", INCARNATION.dropLast(1), INCARNATION + "A", INCARNATION + "==",
            "+" + INCARNATION.drop(1), "/" + INCARNATION.drop(1), " $INCARNATION",
            "$INCARNATION\n", "$INCARNATION\r\n", "$INCARNATION\u0000",
            "\u0430" + INCARNATION.drop(1), "\uD800" + INCARNATION.drop(1),
            "\"" + INCARNATION.drop(1), "\\" + INCARNATION.drop(1))) {
            invalid { KillTokenWire.validateScope(SERVER, ACCOUNT, id) }
            invalid { KillTokenWire.validateState(1, HASH1, id) }
            invalid { registration(incarnation = id) }
            invalid { registration(requestId = id) }
        }
    }

    @Test fun serverUsesTheFrozenJsFormatIncludingItsLengthAndPortBounds() {
        val longest = "https://" + "a".repeat(253) + ":99999"
        // These are format checks, not DNS resolution or a port availability policy.
        for (server in listOf(SERVER, "https://other.example", "https://a", "https://0",
            "https://a-b.example:10", "https://a:65535", "https://a..b", longest)) {
            KillTokenWire.validateScope(server, ACCOUNT, INCARNATION)
            val expected = FIRST.replace(SERVER, server)
            assertArrayEquals(utf8(expected), registration(server = server))
        }
        assertTrue(registration(server = longest, prev = 999_999_999L).size <= 1024)
    }

    @Test fun serverRejectsPathsCredentialsCaseWhitespaceAndJsonInjection() {
        for (server in listOf("", "https://", "http://a", "HTTPS://a", "https://A",
            "https://a/", "https://a/path", "https://a?q=1", "https://a#fragment",
            "https://user@a", "https://a\\b", "https://a\"b", "https://a\n",
            "https://a\r\n", "https://a\u0000", " https://a", "https://\u0430",
            "https://\uD800", "https://a_b", "https://-a", "https://[::1]",
            "https://a:0", "https://a:1", "https://a:01", "https://a:100000",
            "https://" + "a".repeat(254))) {
            invalid { KillTokenWire.validateScope(server, ACCOUNT, INCARNATION) }
            invalid { registration(server = server) }
        }
    }

    @Test fun registrationIncrementsRevisionExactlyThroughMaximum() {
        for (prev in listOf(0L, 1L, 999_999_998L, 999_999_999L)) {
            val next = prev + 1
            val expected = FIRST.replace("\"prev\":0,\"next\":1", "\"prev\":$prev,\"next\":$next")
            assertArrayEquals(utf8(expected), registration(prev = prev))
        }
        for (prev in listOf(Long.MIN_VALUE, -1L, 1_000_000_000L, 1_000_000_001L, Long.MAX_VALUE)) {
            invalid { registration(prev = prev) }
        }
    }

    @Test fun zeroStateRequiresBothNullsAndPositiveStateRequiresBothValues() {
        KillTokenWire.validateState(0, null, null)
        for (hash in listOf(null, HASH1)) {
            for (requestId in listOf(null, REQUEST1)) {
                if (hash != null || requestId != null) {
                    invalid { KillTokenWire.validateState(0, hash, requestId) }
                }
                for (revision in listOf(1L, 999_999_999L, 1_000_000_000L)) {
                    if (hash != null && requestId != null) {
                        KillTokenWire.validateState(revision, hash, requestId)
                    } else {
                        invalid { KillTokenWire.validateState(revision, hash, requestId) }
                    }
                }
            }
        }
        invalid { KillTokenWire.validateState(0, "", "") }
        for (revision in listOf(Long.MIN_VALUE, -1L, 1_000_000_001L, Long.MAX_VALUE)) {
            invalid { KillTokenWire.validateState(revision, null, null) }
            invalid { KillTokenWire.validateState(revision, HASH1, REQUEST1) }
        }
    }

    @Test fun hashFieldsRequireExactly64LowercaseHexCharacters() {
        for (hash in listOf("", HASH1.dropLast(1), HASH1 + "0", HASH1.uppercase(),
            "g" + HASH1.drop(1), " $HASH1", "$HASH1\n", "$HASH1\u0000",
            "\"" + HASH1.drop(1), "\\" + HASH1.drop(1))) {
            invalid { KillTokenWire.validateState(1, hash, REQUEST1) }
            invalid { registration(hash = hash) }
        }
        for (hash in listOf("0".repeat(64), "f".repeat(64), HASH1)) {
            KillTokenWire.validateState(1, hash, REQUEST1)
            registration(hash = hash)
        }
    }

    @Test fun signingInputHasExactDomainAndUnchangedBytesForEverySharedRegistration() {
        val prefix = hex("534b414d2d6b696c6c2d746f6b656e2d76313a")
        for (expected in listOf(FIRST, ROTATE, THIRD, FOREIGN_SERVER, FOREIGN_INCARNATION,
            OTHER_ACCOUNT_REGISTRATION)) {
            val bytes = utf8(expected)
            assertArrayEquals(prefix + bytes, KillTokenWire.signingInput(bytes))
            assertArrayEquals(utf8(expected), bytes)
        }
    }

    @Test fun signingInputIsBoundedAndCopiesBytesWithoutParsing() {
        for (size in listOf(1, 1024)) {
            val bytes = ByteArray(size) { index -> (index * 31 + 255).toByte() }
            val original = bytes.copyOf()
            val signed = KillTokenWire.signingInput(bytes)
            assertArrayEquals(utf8("SKAM-kill-token-v1:") + original, signed)
            bytes.fill(0)
            assertArrayEquals(original, signed.copyOfRange(19, signed.size))
            signed.fill(0)
            assertArrayEquals(utf8("SKAM-kill-token-v1:") + original, KillTokenWire.signingInput(original))
        }
        invalid { KillTokenWire.signingInput(byteArrayOf()) }
        invalid { KillTokenWire.signingInput(ByteArray(1025)) }
    }

    private fun registration(
        server: String = SERVER,
        account: String = ACCOUNT,
        incarnation: String = INCARNATION,
        prev: Long = 0,
        hash: String = HASH1,
        requestId: String = REQUEST1
    ) = KillTokenWire.registration(server, account, incarnation, prev, hash, requestId)

    private fun assertRegistration(prev: Long, hash: String, requestId: String, expected: String) {
        assertArrayEquals(utf8(expected), registration(prev = prev, hash = hash, requestId = requestId))
    }

    private fun invalid(block: () -> Unit) {
        val error = assertThrows(VaultException::class.java) { block() }
        assertEquals(VaultError.INVALID, error.code)
        assertEquals("Native history: INVALID", error.message)
        assertNull(error.cause)
    }

    private fun utf8(value: String) = value.toByteArray(Charsets.UTF_8)
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    // Same deterministic PUBLIC test bytes as scripts/generate-kill-token-vectors.mjs.
    // No token is represented as a String, even in this test fixture.
    private fun publicToken(number: Int) = MessageDigest.getInstance("SHA-256")
        .digest(utf8("SKAM-kill-token-vector:token-$number"))

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        // Public expected values extracted from scripts/fixtures/kill-token-v1.json.
        // Fixture SHA-256 (exact LF bytes): 46b56c634e4df87c975adbb1f27b1e2d1d81a295b70dcd0c42e8faa6ef5e72d6
        // Plain JUnit/JDK only; no new JSON dependency or Android JSONObject stubs.
        private const val SERVER = """https://app.skammessenger.com"""
        private const val ACCOUNT = """BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o"""
        private const val INCARNATION = """F65yaE3ZLYhJ7ePj3ZabFQ"""
        private const val OTHER_ACCOUNT = """MWyup-1bUgVRngq93a3nc8fKSpVrlJRkbld9K9YLE-U"""
        private const val HASH1 = """7168c22f1f439a18759828b3ab62bd172327d04dbc8e866ca73ef2dbb0160a16"""
        private const val HASH2 = """54ab67108d47555bb3db64b32545b2398b6f41a5a2abcdc1e5c00958545738df"""
        private const val HASH3 = """60446dca932a791d4571cb8c566b847bf89e489e8a30ba567b11e15e97f86d17"""
        private const val HASH_INPUT1 = """534b414d2d6b696c6c2d746f6b656e2d686173682d76313a06b1b90a56442aaafd967685edf66d5d37f08d835aa6b6c7926b06c13fb9ef7a8358743b910ef104dddd640558d7ad9bb7c857d369354024487020245bda1791"""
        private const val REQUEST1 = """XWTewxnEQuw1qjBpySithQ"""
        private const val REQUEST2 = """adKD0ggaFtvzXiXTDVs-8Q"""
        private const val REQUEST3 = """IKzFzG72IT9wulhK3KGPDw"""
        private const val FIRST_SHA256 = """9d855d75096b1918c40b9d2556deee64280893d1ebf85f4ba4e712e486782235"""
        private const val ROTATE_SHA256 = """1ac598450fb6aaa71ff373ece7c489c82cfece17a2b461f9cb3a3fa2661ba2e2"""
        private const val THIRD_SHA256 = """ee65380810607d68eb2b4768b7a535ad4aee1bcaef5842cfeb6c6af1057f3694"""
        private const val FIRST = """{"v":1,"op":"register","server":"https://app.skammessenger.com","account":"BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o","incarnation":"F65yaE3ZLYhJ7ePj3ZabFQ","prev":0,"next":1,"hash":"7168c22f1f439a18759828b3ab62bd172327d04dbc8e866ca73ef2dbb0160a16","requestId":"XWTewxnEQuw1qjBpySithQ"}"""
        private const val ROTATE = """{"v":1,"op":"register","server":"https://app.skammessenger.com","account":"BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o","incarnation":"F65yaE3ZLYhJ7ePj3ZabFQ","prev":1,"next":2,"hash":"54ab67108d47555bb3db64b32545b2398b6f41a5a2abcdc1e5c00958545738df","requestId":"adKD0ggaFtvzXiXTDVs-8Q"}"""
        private const val THIRD = """{"v":1,"op":"register","server":"https://app.skammessenger.com","account":"BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o","incarnation":"F65yaE3ZLYhJ7ePj3ZabFQ","prev":2,"next":3,"hash":"60446dca932a791d4571cb8c566b847bf89e489e8a30ba567b11e15e97f86d17","requestId":"IKzFzG72IT9wulhK3KGPDw"}"""
        private const val FOREIGN_SERVER = """{"v":1,"op":"register","server":"https://other.example","account":"BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o","incarnation":"F65yaE3ZLYhJ7ePj3ZabFQ","prev":0,"next":1,"hash":"7168c22f1f439a18759828b3ab62bd172327d04dbc8e866ca73ef2dbb0160a16","requestId":"95NZalAD5kk62H_7xuK-Bw"}"""
        private const val FOREIGN_INCARNATION = """{"v":1,"op":"register","server":"https://app.skammessenger.com","account":"BrG5ClZEKqr9lnaF7fZtXTfwjYNaprbHkmsGwT-573o","incarnation":"rDJDiCOnPio5PrHtXhHgfw","prev":0,"next":1,"hash":"7168c22f1f439a18759828b3ab62bd172327d04dbc8e866ca73ef2dbb0160a16","requestId":"UBjQhsVLgm9eSaD5U9e_nw"}"""
        private const val OTHER_ACCOUNT_REGISTRATION = """{"v":1,"op":"register","server":"https://app.skammessenger.com","account":"MWyup-1bUgVRngq93a3nc8fKSpVrlJRkbld9K9YLE-U","incarnation":"F65yaE3ZLYhJ7ePj3ZabFQ","prev":0,"next":1,"hash":"5f10d5cffce1d726bd5f24378e80046931b2ec8162096829c1933349db4e9184","requestId":"ZZnV78ebC_1eXnxZ9i0J8w"}"""
        private const val OTHER_INCARNATION = """rDJDiCOnPio5PrHtXhHgfw"""
        private const val FOREIGN_SERVER_REQUEST = """95NZalAD5kk62H_7xuK-Bw"""
        private const val FOREIGN_INCARNATION_REQUEST = """UBjQhsVLgm9eSaD5U9e_nw"""
        private const val OTHER_ACCOUNT_REQUEST = """ZZnV78ebC_1eXnxZ9i0J8w"""
        private const val OTHER_ACCOUNT_HASH = """5f10d5cffce1d726bd5f24378e80046931b2ec8162096829c1933349db4e9184"""
    }
}
