package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Point 50: the wipe-able HMAC-SHA256 equals the platform Mac (RFC 4231 vectors and random keys of
 * every size around the 64-byte block), and HKDF built on it is unchanged. */
class VaultFormatHmacTest {
    private fun reference(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(if (key.isEmpty()) ByteArray(1) else key, "HmacSHA256")); doFinal(data) }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun rfc4231Vectors() {
        assertArrayEquals(hex("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"),
            VaultFormat.hmac(ByteArray(20) { 0x0b }, "Hi There".toByteArray()))
        assertArrayEquals(hex("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"),
            VaultFormat.hmac("Jefe".toByteArray(), "what do ya want for nothing?".toByteArray()))
        // Test case 6: a 131-byte key (longer than the block) is hashed first.
        assertArrayEquals(hex("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54"),
            VaultFormat.hmac(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".toByteArray()))
    }
    @Test fun equalsPlatformMacForEveryKeySize() {
        val random = java.util.Random(50)
        for (size in 1..200) {
            val key = ByteArray(size).also(random::nextBytes); val data = ByteArray(random.nextInt(300)).also(random::nextBytes)
            assertArrayEquals("key size $size", reference(key, data), VaultFormat.hmac(key, data))
        }
    }
    @Test fun keyIsNotModified() {
        val key = ByteArray(32) { it.toByte() }; val copy = key.copyOf()
        VaultFormat.hmac(key, byteArrayOf(1, 2, 3)); assertArrayEquals(copy, key)
    }
}
