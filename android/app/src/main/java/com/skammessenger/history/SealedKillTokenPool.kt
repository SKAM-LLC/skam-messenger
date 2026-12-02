package com.skammessenger.history

/** Native-only seal/open primitive. Does not register tokens, expose readiness, persist or delete. */
internal class SealedKillTokenPool(private val crypto: VaultCrypto) {
    fun seal(context: KillPoolContext, pair: KillPoolPair, erase: Boolean = false): ByteArray {
        val publicKey = context.publicKey()
        val entry = ByteArray(KillTokenPoolCodec.ENTRY_BYTES)
        try {
            for (cell in 0..1) {
                val plain = KillTokenPoolCodec.encode(context, cell, pair.candidate(cell), erase, crypto::random)
                val sealed = try { crypto.seal(plain, publicKey) } finally { plain.fill(0) }
                try {
                    demand(sealed.size == KillTokenPoolCodec.CELL_BYTES)
                    sealed.copyInto(entry, cell * KillTokenPoolCodec.CELL_BYTES)
                } finally { sealed.fill(0) }
            }
            return entry
        } catch (e: Throwable) { entry.fill(0); throw e }
        finally { publicKey.fill(0) }
    }

    /** Whether this cell's account is hidden - its first cell opened and decoded (its binding
     * checked) with the duress header's borrowed pool key. */
    fun erases(context: KillPoolContext, entry: ByteArray, secretKey: ByteArray): Boolean {
        demand(entry.size == KillTokenPoolCodec.ENTRY_BYTES && secretKey.size == 32, VaultError.INVALID)
        val publicKey = context.publicKey()
        val sealed = entry.copyOfRange(0, KillTokenPoolCodec.CELL_BYTES)
        try {
            val plain = crypto.open(sealed, publicKey, secretKey)
            try { KillTokenPoolCodec.decode(context, 0, plain)?.close(); return KillTokenPoolCodec.erases(plain) } finally { plain.fill(0) }
        } finally { sealed.fill(0); publicKey.fill(0) }
    }
    /** Private key is borrowed from an authenticated native header, never returned or retained. */
    fun open(context: KillPoolContext, entry: ByteArray, secretKey: ByteArray): KillPoolPair {
        demand(entry.size == KillTokenPoolCodec.ENTRY_BYTES && secretKey.size == 32, VaultError.INVALID)
        val publicKey = context.publicKey()
        var active: KillPoolCandidate? = null
        var pending: KillPoolCandidate? = null
        try {
            fun read(cell: Int): KillPoolCandidate? {
                val sealed = entry.copyOfRange(cell * 512, (cell + 1) * 512)
                val plain = try { crypto.open(sealed, publicKey, secretKey) } finally { sealed.fill(0) }
                return try { KillTokenPoolCodec.decode(context, cell, plain) } finally { plain.fill(0) }
            }
            active = read(0); pending = read(1)
            return KillPoolPair.take(active, pending).also { active = null; pending = null }
        } finally { active?.close(); pending?.close(); publicKey.fill(0) }
    }
}
