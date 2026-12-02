package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test

class WalletRecoveryTest {
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Invalid payload accepted") } catch (_: Exception) {}
    }
    @Test fun roundTripAndClose() {
        val entropy = ByteArray(32) { it.toByte() }
        val recovery = WalletRecovery(entropy, " Test passphrase ")
        val encoded = recovery.encode()
        WalletRecovery.decode(encoded).use { restored -> restored.useMaterial { e, p -> assertArrayEquals(entropy,e); assertEquals(" Test passphrase ",String(p,Charsets.UTF_8)) } }
        assertFalse(recovery.toString().contains("passphrase"))
        recovery.close(); rejects { recovery.encode() }
        encoded.fill(0)
    }
    @Test fun callerCannotMutateOwnedEntropy() {
        val input = ByteArray(16) { 42 }; val recovery = WalletRecovery(input, "")
        input.fill(0)
        recovery.useMaterial { e, _ -> assertEquals(42, e[0].toInt()); e.fill(0) }
        recovery.useMaterial { e, _ -> assertEquals(42, e[0].toInt()) }
        recovery.close()
    }
    /** Checklist 50 (2026-10-15): the passphrase is kept as bytes; the copies a loan hands out are zeros once it returns. */
    @Test fun loanedCopiesAreWipedAndThePassphraseKeepsItsMeaning() {
        val recovery = WalletRecovery(ByteArray(16) { 7 }, " Cafe\u0301 ")
        var entropy: ByteArray? = null; var phrase: ByteArray? = null
        recovery.useMaterial { e, p -> entropy = e; phrase = p; assertEquals(" Cafe\u0301 ", String(p, Charsets.UTF_8)) }
        assertTrue(entropy!!.all { it == 0.toByte() }); assertTrue(phrase!!.isNotEmpty() && phrase!!.all { it == 0.toByte() })
        // A composed passphrase is stored NFKD-normalized, as before (the same wallet as Café typed either way).
        WalletRecovery(ByteArray(16), "Café").use { a -> WalletRecovery(ByteArray(16), "Cafe\u0301").use { b ->
            assertArrayEquals(a.encode(), b.encode()) } }
        // A payload whose passphrase is not normalized (not written by this class) keeps its old meaning: normalized on decode.
        val raw = "Café".toByteArray(Charsets.UTF_8)
        val legacy = java.nio.ByteBuffer.allocate(4 + 16 + raw.size).put(1).put(16).putShort(raw.size.toShort()).put(ByteArray(16)).put(raw).array()
        WalletRecovery.decode(legacy).use { it.useMaterial { _, p -> assertEquals("Cafe\u0301", String(p, Charsets.UTF_8)) } }
        val nul = java.nio.ByteBuffer.allocate(4 + 16 + 3).put(1).put(16).putShort(3).put(ByteArray(16)).put(byteArrayOf(97, 0, 98)).array()
        rejects { WalletRecovery.decode(nul) }
        recovery.close(); rejects { recovery.useMaterial { _, _ -> Unit } }
    }
    @Test fun malformedPayloadIsRejected() {
        val good = WalletRecovery(ByteArray(16), "").use { it.encode() }
        rejects { WalletRecovery.decode(good + byteArrayOf(0)) }
        rejects { WalletRecovery.decode(good.copyOf().also { it[0]=2 }) }
        rejects { WalletRecovery.decode(good.copyOf().also { it[1]=0 }) }
        rejects { WalletRecovery.decode(good.dropLast(1).toByteArray()) }
        rejects { WalletRecovery.decode(good.copyOf().also { it[3]=127 }) }
        val invalidUtf8 = good.copyOf(good.size+1).also { it[3]=1; it[it.lastIndex]=0xff.toByte() }
        rejects { WalletRecovery.decode(invalidUtf8) }
    }
}
