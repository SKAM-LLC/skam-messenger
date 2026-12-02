package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/** The phrase's row in the vault reads back exactly, and anything
 * else is a damaged row (CORRUPT), never another phrase. */
class NativeAccountPhraseCodecTest {
    private val entropy = ByteArray(16) { (it * 13 + 1).toByte() }
    private fun corrupt(raw: ByteArray) {
        try { NativeAccountPhraseCodec.decode(raw).close(); fail("expected CORRUPT") }
        catch (e: VaultException) { assertEquals(VaultError.CORRUPT, e.code) }
    }

    @Test fun thePhraseReadsBackExactly() {
        val raw = NativeAccountPhrase.copy(entropy).use { NativeAccountPhraseCodec.encode(it) }
        NativeAccountPhraseCodec.decode(raw).use { p -> p.useEntropy { assertArrayEquals(entropy, it) } }
    }

    @Test fun everythingElseIsDamaged() {
        val raw = NativeAccountPhrase.copy(entropy).use { NativeAccountPhraseCodec.encode(it) }
        for (n in 0 until raw.size) corrupt(raw.copyOf(n))
        corrupt(raw + byteArrayOf(0))
        corrupt(VaultFormat.pack { int(1); int(4); int(1); bytes(entropy) })       // the identity's subtype
        corrupt(VaultFormat.pack { int(2); int(10); int(1); bytes(entropy) })      // another version
        corrupt(VaultFormat.pack { int(1); int(10); int(2); bytes(entropy) })      // another scheme
        corrupt(VaultFormat.pack { int(1); int(10); int(1); bytes(ByteArray(32)) }) // 24 words' worth
    }

    @Test fun onlySixteenBytesAreAPhrase() {
        for (n in listOf(0, 15, 17, 32)) try { NativeAccountPhrase.copy(ByteArray(n)); fail("$n bytes") }
            catch (e: VaultException) { assertEquals(VaultError.INVALID, e.code) }
        // A closed copy keeps nothing.
        val p = NativeAccountPhrase.copy(entropy); p.close()
        try { p.useEntropy { }; fail("closed") } catch (e: VaultException) { assertEquals(VaultError.LOCKED, e.code) }
    }
}
