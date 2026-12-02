package com.skammessenger.history

/** The steps a 12-word account takes outside the vault - its key
 * made from the words one way, and the words' entropy kept for its vault until the first setup stores it. */
internal object NativeTwelve {
    /** The account seed of [entropy] (the caller owns it), the entropy waiting for that account (NativePhrasePending). */
    fun prepare(entropy: ByteArray): ByteArray {
        val seed = NativePhraseSeed.seed(entropy)
        try { NativePhrasePending.put(NativePhraseSeed.account(seed), entropy) }
        catch (error: Throwable) { seed.fill(0); throw error }
        return seed
    }
    /** The restore handle of what another phone's QR brought ([secret], ours: wiped here) - a 12-word account's 16 bytes of
     * entropy (its key made from them, the entropy waiting for its vault) or an older account's 32-byte seed. */
    fun handleOf(secret: ByteArray): String {
        try {
            if (secret.size != NativePhraseSeed.ENTROPY) return NativeRestorePhrase.put(secret.copyOf())
            return NativeRestorePhrase.put(prepare(secret))
        } finally { secret.fill(0) }
    }
}
