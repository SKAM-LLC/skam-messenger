package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Review P2-3: the phrase typed back on the same phone decodes to exactly the seed the backup screen
 * showed (the v1 BIP-39 words), and every other input is refused with a reason a person can act on. Pure codec. */
class NativeRecoveryWordsTest {
    private val list: List<String> = listOf("src/main/res/raw/bip39_english.txt", "app/src/main/res/raw/bip39_english.txt")
        .map(::File).first { it.isFile }.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
    private val seed = ByteArray(32) { (it + 1).toByte() }
    private val words = "absurd avoid scissors anxiety gather lottery category door army half long cage bachelor another " +
        "expect people blade school educate curtain scrub monitor lady beyond"

    @Test fun theShownWordsDecodeToTheSameSeed() {
        assertEquals(words.split(" "), NativeRecoveryWords.encode(seed, list))
        val decoded = NativeRecoveryWords.decode(NativeRecoveryWords.words(words), list)
        assertArrayEquals(seed, (decoded as NativeRecoveryWords.Decoded.Seed).seed)
        // Numbering, capitals, commas and line breaks as people write them on paper.
        val written = words.split(" ").mapIndexed { i, w -> "${i + 1}. ${if (i % 3 == 0) w.uppercase() else w}," }.joinToString("\n")
        assertArrayEquals(seed, (NativeRecoveryWords.decode(NativeRecoveryWords.words(written), list) as NativeRecoveryWords.Decoded.Seed).seed)
    }

    @Test fun otherInputIsRefusedWithItsReason() {
        val typed = NativeRecoveryWords.words(words)
        assertEquals(23, (NativeRecoveryWords.decode(typed.dropLast(1), list) as NativeRecoveryWords.Decoded.Count).words)
        assertEquals(5, (NativeRecoveryWords.decode(typed.toMutableList().also { it[4] = "skam" }, list) as NativeRecoveryWords.Decoded.Word).position)
        val swapped = typed.toMutableList().also { val a = it[0]; it[0] = it[1]; it[1] = a }
        assertSame(NativeRecoveryWords.Decoded.Checksum, NativeRecoveryWords.decode(swapped, list))
        assertTrue(NativeRecoveryWords.words("").isEmpty())
    }

    /** BIP-39's published vectors for 16 bytes, so the same words open the same
     * wallet in Trust or MetaMask; the words decode back to their entropy, and the account's key comes from it one way. */
    @Test fun twelveWordsFollowTheStandardAndComeBack() {
        val vectors = mapOf(
            ByteArray(16) to "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
            ByteArray(16) { 0x7f } to "legal winner thank year wave sausage worth useful legal winner thank yellow",
            ByteArray(16) { 0x80.toByte() } to "letter advice cage absurd amount doctor acoustic avoid letter advice cage above",
            ByteArray(16) { 0xff.toByte() } to "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong")
        val seeds = HashSet<String>()
        for ((entropy, phrase) in vectors) {
            assertEquals(phrase.split(" "), NativeRecoveryWords.encodeTwelve(entropy, list))
            val back = NativeRecoveryWords.decode(phrase.split(" "), list) as NativeRecoveryWords.Decoded.Twelve
            assertArrayEquals(entropy, back.entropy)
            // One way and fixed: the same words, the same key; other words, another; the key holds nothing of the words.
            val accountSeed = NativePhraseSeed.seed(entropy)
            assertArrayEquals(accountSeed, NativePhraseSeed.seed(entropy.copyOf()))
            assertEquals(32, accountSeed.size)
            assertTrue((0..16).none { i -> accountSeed.copyOfRange(i, i + 16).contentEquals(entropy) })
            seeds += accountSeed.joinToString("") { "%02x".format(it) }
        }
        assertEquals(vectors.size, seeds.size)
        // A 24-word account stays 24 words.
        assertEquals(24, NativeRecoveryWords.encode(seed, list).size)
        // A wrong last word fails the 4-bit checksum; 13 words are neither length.
        val typed = "legal winner thank year wave sausage worth useful legal winner thank zoo".split(" ")
        assertSame(NativeRecoveryWords.Decoded.Checksum, NativeRecoveryWords.decode(typed, list))
        assertEquals(13, (NativeRecoveryWords.decode(typed + "zoo", list) as NativeRecoveryWords.Decoded.Count).words)
    }
}
