package com.skammessenger.ratchet

/** The vault lends a key only to a current transaction, wiping it before returning. No JS key API. */
internal interface RatchetKeySource {
    fun <T> use(tx: RatchetTx, block: (ByteArray) -> T): T
}

/** Compatibility for memory stores and existing test fixtures; this caller already owns the key. */
private class FixedKeySource(private val key: ByteArray) : RatchetKeySource {
    init { require(key.size == 32) { "pickle key must be 32 bytes" } }
    override fun <T> use(tx: RatchetTx, block: (ByteArray) -> T): T = block(key)
}
internal fun FixedRatchetKeySource(key: ByteArray): RatchetKeySource = FixedKeySource(key)
