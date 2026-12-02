package com.skammessenger.wallet

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.*
import org.junit.Test

class WalletEnvelopeTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun encrypt(data: ByteArray): ByteArray = WalletEnvelope.encrypt(
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }, data).encode()
    private fun decrypt(data: ByteArray): ByteArray {
        val parsed = WalletEnvelope.parse(data)
        return parsed.decrypt(Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, parsed.iv()))
        })
    }
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Invalid envelope accepted") } catch (_: Exception) {}
    }
    @Test fun roundTripAndRandomizedCiphertext() {
        val data = "PUBLIC TEST PAYLOAD, NOT A WALLET".toByteArray()
        val a = encrypt(data); val b = encrypt(data)
        assertArrayEquals(data, decrypt(a)); assertArrayEquals(data, decrypt(b))
        assertFalse(a.contentEquals(b))
        assertFalse(String(a, Charsets.ISO_8859_1).contains(String(data)))
    }
    @Test fun rejectsTamperedNonceCiphertextAndTag() {
        val packed = encrypt(ByteArray(32) { it.toByte() })
        for (at in listOf(4, 19, 20, packed.lastIndex)) {
            val bad = packed.copyOf(); bad[at] = (bad[at].toInt() xor 1).toByte()
            rejects { decrypt(bad) }
        }
    }
    @Test fun strictVersionBoundsAndNoTrailingBytes() {
        val packed = encrypt(byteArrayOf(42))
        rejects { WalletEnvelope.parse(packed.copyOf().also { it[3] = 2 }) }
        rejects { WalletEnvelope.parse(packed + byteArrayOf(0)) }
        rejects { WalletEnvelope.parse(packed.dropLast(1).toByteArray()) }
        rejects { WalletEnvelope.parse(ByteArray(WalletEnvelope.MAX_FILE_BYTES + 1)) }
        rejects { WalletEnvelope.parse(packed.copyOf().also { ByteBuffer.wrap(it).putInt(16, -1) }) }
        rejects { encrypt(byteArrayOf()) }
        rejects { encrypt(ByteArray(WalletEnvelope.MAX_SECRET_BYTES + 1)) }
        assertEquals(WalletEnvelope.MAX_SECRET_BYTES, decrypt(encrypt(ByteArray(WalletEnvelope.MAX_SECRET_BYTES))).size)
    }
    @Test fun wrongKeyAndWrongDomainCannotDecrypt() {
        val packed = encrypt(byteArrayOf(1)); val envelope = WalletEnvelope.parse(packed)
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        rejects { envelope.decrypt(Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, other, GCMParameterSpec(128, envelope.iv()))
        }) }
        val wrong = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD("SKAM-auth-v1:".toByteArray()) }
        val encrypted = wrong.doFinal(byteArrayOf(1))
        val forged = ByteBuffer.allocate(20 + encrypted.size).put(byteArrayOf(0x53,0x4b,0x57,1)).put(wrong.iv).putInt(encrypted.size).put(encrypted).array()
        rejects { decrypt(forged) }
    }
}
