package com.skammessenger.history

/** Metadata binding for canonical text accepted by the owner in a committed native transaction.
 * Shape alone is not proof of authentication or commit. The owner checks scope, content digest,
 * routing and the referenced history row; this codec has no plaintext, secret keys or storage APIs.
 */
internal data class DmTextAcceptance(
    val author: String,
    val peer: String,
    val logicalId: String,
    val revision: Long,
    val createdAt: Long,
    val bodyDigest: String,
    val historyRecordId: String,
    val outgoing: Boolean,
    val historyDuplicate: Boolean
)

/** Version 1: declaration-order fields using VaultFormat length-prefixed UTF-8 text,
 * big-endian longs and exactly 0/1 big-endian ints for the two booleans.
 */
internal object DmTextAcceptanceCodec {
    const val MAX_BYTES = 512
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private val ACCOUNT = IdShape.KEY_32
    private val ID = IdShape.ID_16
    private val HEX = IdShape.HEX_32

    /** Inner format 2 adds edits and tombstones (later revisions of the same logicalId); the encoding always
     * carried the revision, only the accepted range grew. */
    fun validate(value: DmTextAcceptance) {
        demand(ACCOUNT.matches(value.author) && ACCOUNT.matches(value.peer) &&
            ID.matches(value.logicalId) && value.revision in 0..SAFE && value.createdAt in 0..SAFE &&
            HEX.matches(value.bodyDigest) && HEX.matches(value.historyRecordId), VaultError.INVALID)
    }

    fun encode(value: DmTextAcceptance): ByteArray {
        validate(value)
        val raw = VaultFormat.pack {
            int(VERSION)
            text(value.author); text(value.peer); text(value.logicalId)
            long(value.revision); long(value.createdAt)
            text(value.bodyDigest); text(value.historyRecordId)
            int(if (value.outgoing) 1 else 0)
            int(if (value.historyDuplicate) 1 else 0)
        }
        if (raw.size !in 1..MAX_BYTES) {
            raw.fill(0)
            throw VaultException(VaultError.INVALID)
        }
        return raw
    }

    fun decode(raw: ByteArray): DmTextAcceptance {
        // The input bound is checked before parsing or allocating any decoded fields.
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val author = d.text(43)
        val peer = d.text(43)
        val logicalId = d.text(22)
        val revision = d.long()
        val createdAt = d.long()
        val bodyDigest = d.text(64)
        val historyRecordId = d.text(64) // VaultCrypto.randomId(): 32 bytes rendered as 64 hex chars.
        val outgoing = d.int()
        demand(outgoing in 0..1)
        val historyDuplicate = d.int()
        demand(historyDuplicate in 0..1)
        d.end()
        val value = DmTextAcceptance(author, peer, logicalId, revision, createdAt, bodyDigest,
            historyRecordId, outgoing == 1, historyDuplicate == 1)
        try { validate(value) }
        catch (e: VaultException) {
            if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT)
            throw e
        }
        return value
    }
}
