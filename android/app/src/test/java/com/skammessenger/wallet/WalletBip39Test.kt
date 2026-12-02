package com.skammessenger.wallet

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Checklist 50 (2026-10-15): the String-free BIP39 codec against the standard's published vectors (trezor/python-mnemonic
 * vectors.json, English) and the input rules WalletRecoveryInput.words applied before. */
class WalletBip39Test {
    private fun hex(s:String)=ByteArray(s.length/2) { s.substring(it*2,it*2+2).toInt(16).toByte() }
    private fun phrase(entropy:ByteArray)=WalletBip39.indices(entropy).joinToString(" ") { WalletBip39.word(it) }
    private fun rejects(block:()->Unit) { try { block();fail("accepted") } catch(_:IllegalArgumentException) {} }
    private val vectors=listOf(
        "00000000000000000000000000000000" to "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        "7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f" to "legal winner thank year wave sausage worth useful legal winner thank yellow",
        "80808080808080808080808080808080" to "letter advice cage absurd amount doctor acoustic avoid letter advice cage above",
        "ffffffffffffffffffffffffffffffff" to "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong",
        "000000000000000000000000000000000000000000000000" to "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon agent",
        "ffffffffffffffffffffffffffffffffffffffffffffffff" to "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo when",
        "0000000000000000000000000000000000000000000000000000000000000000" to "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art",
        "7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f7f" to "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title",
        "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff" to "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo vote",
        "9e885d952ad362caeb4efe34a8e91bd2" to "ozone drill grab fiber curtain grace pudding thank cruise elder eight picnic",
        "c0ba5a8e914111210f2bd131f3d5e08d" to "scheme spot photo card baby mountain device kick cradle pact join borrow",
        "f585c11aec520db57dd353c69554b21a89b20fb0650966fa0a9d6f74fd989d8f" to "void come effort suffer camp survey warrior heavy shoot primary clutch crush open amazing screen patrol group space point ten exist slush involve unfold")

    @Test fun theWordListIsTheOfficialEnglishOne() {
        assertEquals(2048,WalletBip39Words.LIST.size)
        val digest=MessageDigest.getInstance("SHA-256").digest((WalletBip39Words.LIST.joinToString("\n")+"\n").toByteArray(Charsets.UTF_8))
        assertEquals("2f5eed53a4727b4bf8880d8f3f199efc90e58503646d9ff8eff3a2ed3b24dbda",digest.joinToString("") { "%02x".format(it) })
        assertEquals(WalletBip39Words.LIST.sorted(),WalletBip39Words.LIST.toList()) // the lookup is a binary search
    }
    @Test fun publishedVectorsBothWays() {
        for((entropy,words) in vectors) {
            assertEquals(entropy,words,phrase(hex(entropy)))
            assertArrayEquals(words,hex(entropy),WalletBip39.entropy(WalletBip39.parse(words.toCharArray())))
        }
    }
    @Test fun everyLengthRoundTrips() {
        val random=java.util.Random(50)
        for(size in listOf(16,20,24,28,32))repeat(50) {
            val entropy=ByteArray(size).also(random::nextBytes)
            val indices=WalletBip39.indices(entropy)
            assertEquals(size*8*33/32/11,indices.size)
            assertArrayEquals(entropy,WalletBip39.entropy(indices))
        }
    }
    @Test fun typedInputFollowsTheOldRules() {
        val words="abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val expected=hex("00000000000000000000000000000000")
        assertArrayEquals(expected,WalletBip39.entropy(WalletBip39.parse(("  "+words.uppercase().replace(" ","\n\t")+"  ").toCharArray())))
        rejects { WalletBip39.parse(words.replaceFirst("abandon","aband0n").toCharArray()) }
        rejects { WalletBip39.parse((words+"\u0000").toCharArray()) }
        rejects { WalletBip39.parse(("1. "+words).toCharArray()) }
        rejects { WalletBip39.parse((words+" abandon").toCharArray()) }
        rejects { WalletBip39.parse(words.replaceFirst("abandon","abandonx").toCharArray()) }
        rejects { WalletBip39.parse(words.replaceFirst("abandon","é").toCharArray()) }
        // Full-width Latin letters (a CJK keyboard in full-width mode) mean the same words, as the old NFKD path read them.
        val wide=words.map { if(it in 'a'..'z')'\uFF41'+(it-'a') else it }.joinToString("").replaceFirst("\uFF41","\uFF21").toCharArray()
        assertArrayEquals(expected,WalletBip39.entropy(WalletBip39.parse(wide)))
        rejects { WalletBip39.parse(CharArray(513) { ' ' }) }
        rejects { WalletBip39.parse((words+" "+words+" "+words).toCharArray()) } // 36 words
        // A wrong checksum (the last word changed) is refused, as Mnemonic.isValid did.
        rejects { WalletBip39.entropy(WalletBip39.parse(words.replace("about","abandon").toCharArray())) }
        rejects { WalletBip39.entropy(IntArray(12) { 2048 }) }
    }
    @Test fun aSingleTypedWordIsComparedInPlace() {
        val index=WalletBip39Words.LIST.indexOf("legal")
        assertTrue(WalletBip39.matches(" Legal ".toCharArray(),index))
        assertFalse(WalletBip39.matches("legal".toCharArray(),index+1))
        assertFalse(WalletBip39.matches("leg al".toCharArray(),index))
        assertFalse(WalletBip39.matches("".toCharArray(),index))
    }
    @Test fun aRestoredWalletKeepsTheEntropyOfItsPhrase() {
        val (entropy,words)=vectors[9]
        WalletNativeCore.restore(words.toCharArray()," TREZOR").use { recovery ->
            recovery.useMaterial { e,p -> assertArrayEquals(hex(entropy),e);assertEquals(" TREZOR",String(p,Charsets.UTF_8)) }
            val indices=WalletNativeCore.wordIndices(recovery)
            assertEquals(words,indices.joinToString(" ") { WalletBip39.word(it) })
        }
    }
}
