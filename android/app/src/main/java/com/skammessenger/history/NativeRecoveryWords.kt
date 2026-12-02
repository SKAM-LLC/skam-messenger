package com.skammessenger.history

import android.content.Context
import java.security.MessageDigest

/** An account's phrase: BIP-39 English. An account made before 2026-11-22 shows 24 words - the 32-byte Ed25519 seed with 8
 * checksum bits from SHA-256, as v1 did (public/js/bip39.js); a newer one 12 words - 16 bytes of entropy with 4 checksum bits,
 * kept apart in its vault, its key made from them one way (NativePhraseSeed). The same words restore the same account in «Восстановить по фразе». The word list is the published
 * standard (res/raw/bip39_english.txt). */
internal object NativeRecoveryWords {
    @Volatile private var list: List<String>? = null
    fun wordList(context: Context): List<String> = list ?: context.resources.openRawResource(com.skammessenger.R.raw.bip39_english)
        .bufferedReader(Charsets.UTF_8).use { it.readLines() }.filter { it.isNotEmpty() }
        .also { demand(it.size == 2048 && it.toSet().size == 2048, VaultError.CORRUPT); list = it }
    /** The 24 words of an older account's [seed] (32 bytes). */
    fun encode(seed: ByteArray, words: List<String>): List<String> {
        demand(seed.size == 32 && words.size == 2048, VaultError.INVALID)
        return bip39(seed, words)
    }
    /** The 12 words of a newer account's phrase ([entropy], 16 bytes, from its vault). */
    fun encodeTwelve(entropy: ByteArray, words: List<String>): List<String> {
        demand(entropy.size == NativePhraseSeed.ENTROPY && words.size == 2048, VaultError.INVALID)
        return bip39(entropy, words)
    }
    /** BIP-39 of [entropy] (16 or 32 bytes): the bytes then the first ENT/32 bits of their SHA-256, 11 bits a word. */
    private fun bip39(entropy: ByteArray, words: List<String>): List<String> {
        demand((entropy.size == 16 || entropy.size == 32) && words.size == 2048, VaultError.INVALID)
        val hash = MessageDigest.getInstance("SHA-256").digest(entropy)
        try {
            val count = entropy.size * 3 / 4 // 12 or 24
            val out = ArrayList<String>(count)
            var acc = 0; var bits = 0
            for (i in 0..entropy.size) {
                acc = (acc shl 8) or ((if (i < entropy.size) entropy[i] else hash[0]).toInt() and 0xff); bits += 8
                while (bits >= 11 && out.size < count) { bits -= 11; out += words[(acc shr bits) and 0x7ff] }
                acc = acc and ((1 shl bits) - 1)
            }
            return out
        } finally { hash.fill(0) }
    }
    /** What [decode] made of typed words. */
    sealed class Decoded {
        /** The 32-byte account seed of 24 words; the caller wipes it. */
        class Seed(val seed: ByteArray) : Decoded()
        /** The 16 bytes of entropy of 12 words (the account's key comes from them: NativePhraseSeed.seed); the caller wipes it. */
        class Twelve(val entropy: ByteArray) : Decoded()
        /** Neither 12 nor 24 words: how many there were. */
        class Count(val words: Int) : Decoded()
        /** The word at [position] (from 1) is not in the list. */
        class Word(val position: Int) : Decoded()
        /** All words are known but the checksum does not match (a wrong word or order). */
        object Checksum : Decoded()
    }
    /** The words of [typed]: lower-case Latin letters only, so numbering, commas and line breaks are ignored. */
    fun words(typed: CharSequence): List<String> = typed.toString().lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
    /** The reverse of [encode] and [encodeTwelve]: 12 or 24 known words, 11 bits each; the last 4 (or 8) bits the start of the
     * entropy's SHA-256. */
    fun decode(typed: List<String>, words: List<String>): Decoded {
        demand(words.size == 2048, VaultError.INVALID)
        if (typed.size != 12 && typed.size != 24) return Decoded.Count(typed.size)
        val index = HashMap<String, Int>(4096).also { map -> words.forEachIndexed { i, w -> map[w] = i } }
        val size = typed.size * 4 / 3 // 16 or 32 bytes of entropy
        val checkBits = size / 4 // 4 or 8
        val out = ByteArray(size + 1)
        try {
            var acc = 0; var bits = 0; var n = 0
            for ((position, word) in typed.withIndex()) {
                val value = index[word] ?: return Decoded.Word(position + 1)
                acc = (acc shl 11) or value; bits += 11
                while (bits >= 8) { bits -= 8; out[n++] = ((acc shr bits) and 0xff).toByte() }
                acc = acc and ((1 shl bits) - 1)
            }
            // 12 words leave 4 bits of the checksum in [acc]; 24 words end on a whole byte.
            val sum = if (checkBits == 8) out[size].toInt() and 0xff else acc and 0x0f
            val entropy = out.copyOfRange(0, size)
            val hash = MessageDigest.getInstance("SHA-256").digest(entropy)
            val matches = ((hash[0].toInt() and 0xff) ushr (8 - checkBits)) == sum
            hash.fill(0)
            if (!matches) { entropy.fill(0); return Decoded.Checksum }
            return if (size == 32) Decoded.Seed(entropy) else Decoded.Twelve(entropy)
        } finally { out.fill(0) }
    }

}
