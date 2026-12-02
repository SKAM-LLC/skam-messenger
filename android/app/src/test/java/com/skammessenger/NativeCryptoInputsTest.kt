package com.skammessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class NativeCryptoInputsTest {
    private fun rejects(body: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { body() }
    }

    @Test
    fun remoteShortNonceIsRejectedBeforeCallingNativeCrypto() {
        // The server previously allowed this canonical one-byte nonce in send_dm.
        val attackerNonce = NativeCryptoInputs.decodeBase64Url("AA")
        var nativeReached = false
        rejects {
            NativeCryptoInputs.box(attackerNonce, ByteArray(32), ByteArray(32))
            nativeReached = true
        }
        assertEquals(false, nativeReached)
    }

    @Test
    fun everyFixedWidthInputRejectsShortAndLongBuffers() {
        val checks: List<Pair<Int, (ByteArray) -> Unit>> = listOf(
            16 to { NativeCryptoInputs.salt(it) },
            32 to { NativeCryptoInputs.edPublicKey(it) },
            64 to { NativeCryptoInputs.edSecretKey(it) },
            32 to { NativeCryptoInputs.curvePublicKey(it) },
            32 to { NativeCryptoInputs.curveSecretKey(it) },
            32 to { NativeCryptoInputs.groupKey(it) },
            64 to { NativeCryptoInputs.signature(it, ByteArray(32)) },
            32 to { NativeCryptoInputs.signature(ByteArray(64), it) },
            24 to { NativeCryptoInputs.secretBox(it, ByteArray(32)) },
            32 to { NativeCryptoInputs.secretBox(ByteArray(24), it) },
            24 to { NativeCryptoInputs.box(it, ByteArray(32), ByteArray(32)) },
            32 to { NativeCryptoInputs.box(ByteArray(24), it, ByteArray(32)) },
            32 to { NativeCryptoInputs.box(ByteArray(24), ByteArray(32), it) },
            24 to { NativeCryptoInputs.group(it, ByteArray(32)) },
            32 to { NativeCryptoInputs.group(ByteArray(24), it) }
        )
        for ((size, check) in checks) {
            check(ByteArray(size))
            for (wrongSize in intArrayOf(0, 1, size - 1, size + 1, size * 2)) {
                rejects { check(ByteArray(wrongSize)) }
            }
        }
    }

    @Test
    fun ciphertextSizesAccountForAuthenticationTagAndSealHeader() {
        // SecretBox, Box and group AEAD all have a 16-byte tag; seals add 48.
        for (overhead in intArrayOf(16, 48)) {
            for (size in 0 until overhead) {
                rejects { NativeCryptoInputs.openedSize(ByteArray(size), overhead) }
            }
            assertEquals(0, NativeCryptoInputs.openedSize(ByteArray(overhead), overhead))
            assertEquals(13, NativeCryptoInputs.openedSize(ByteArray(overhead + 13), overhead))
            assertEquals(overhead, NativeCryptoInputs.encryptedSize(0, overhead))
            assertEquals(13 + overhead, NativeCryptoInputs.encryptedSize(13, overhead))
            rejects { NativeCryptoInputs.encryptedSize(Int.MAX_VALUE, overhead) }
        }
        rejects { NativeCryptoInputs.encryptedSize(-1, 16) }
    }

    @Test
    fun canonicalBase64UrlRemainsByteCompatibleForEveryRemainder() {
        for (size in 0..1024) {
            val input = ByteArray(size) { ((it * 127 + size) and 0xff).toByte() }
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(input)
            assertArrayEquals(input, NativeCryptoInputs.decodeBase64Url(encoded))
        }
        assertArrayEquals(byteArrayOf(0), NativeCryptoInputs.decodeBase64Url(" AA "))
    }

    @Test
    fun truncatedOrNonCanonicalBase64CannotReachNativeCrypto() {
        for (encoded in listOf("A", "AAAAA", "AA=", "AA==", "AA+", "AA/", "A A", "AB", "AAB", "__")) {
            rejects { NativeCryptoInputs.decodeBase64Url(encoded) }
        }
    }
}
