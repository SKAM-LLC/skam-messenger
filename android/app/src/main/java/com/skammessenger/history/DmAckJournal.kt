package com.skammessenger.history

import java.util.Collections

/** Public routing metadata only. No plaintext, secret keys, storage or ACK admission semantics. */
internal data class DmAckEntry(val msgId: Long, val receiptKey: String)
/** GONE: the server no longer holds the envelope (its delivery deadline passed, or its sender's account was deleted), so
 * nothing is left to acknowledge. Terminal like CONFIRMED, but never a delivery: the server recorded no ACK. */
internal enum class DmAckStatus(val code: Int) { PENDING(0), CONFIRMED(1), GONE(2) }
internal data class DmAckWork(val msgId: Long, val receiptKey: String, val device: String,
                            val epoch: Long, val status: DmAckStatus)
/** Direct constructors/copy callers retain ownership of input lists and must not mutate them.
 * Encoding uses a bounded defensive copy; decoded entries are owned and unmodifiable.
 */
internal data class DmAckQueue(val device: String, val epoch: Long, val entries: List<DmAckEntry>)

private object DmAckJournalFields {
    const val VERSION = 1
    const val SAFE = 9007199254740991L
    const val MAX_RECEIPT_BYTES = 109
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val RECEIPT = Regex("dm:([A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]):" +
        "([A-Za-z0-9_-]{21}[AQgw]):([1-9][0-9]{0,15}):([A-Za-z0-9_-]{21}[AQgw])")

    fun positive(value: Long) { demand(value in 1..SAFE, VaultError.INVALID) }
    fun device(value: String) { demand(ID.matches(value), VaultError.INVALID) }
    fun receiptKey(value: String) {
        demand(value.length in 94..MAX_RECEIPT_BYTES, VaultError.INVALID)
        val match = RECEIPT.matchEntire(value) ?: throw VaultException(VaultError.INVALID)
        val epoch = match.groupValues[3].toLongOrNull() ?: throw VaultException(VaultError.INVALID)
        positive(epoch)
    }
    fun bounded(raw: ByteArray, maximum: Int): ByteArray {
        if (raw.size !in 1..maximum) {
            raw.fill(0)
            throw VaultException(VaultError.INVALID)
        }
        return raw
    }
    fun decoded(block: () -> Unit) {
        try { block() }
        catch (e: VaultException) {
            if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT)
            throw e
        }
    }
}

/** Version 1: int version, long msgId, text receiptKey, text device, long epoch, int status.
 * Scope, immutable receipt/history proof and queue/work consistency belong to the owner.
 */
internal object DmAckWorkCodec {
    const val MAX_BYTES = 512

    fun validate(value: DmAckWork) {
        DmAckJournalFields.positive(value.msgId)
        DmAckJournalFields.receiptKey(value.receiptKey)
        DmAckJournalFields.device(value.device)
        DmAckJournalFields.positive(value.epoch)
    }
    fun encode(value: DmAckWork): ByteArray {
        validate(value)
        return DmAckJournalFields.bounded(VaultFormat.pack {
            int(DmAckJournalFields.VERSION); long(value.msgId)
            text(value.receiptKey); text(value.device); long(value.epoch); int(value.status.code)
        }, MAX_BYTES)
    }
    fun decode(raw: ByteArray): DmAckWork {
        demand(raw.size in 1..MAX_BYTES) // Before wrapping/parsing or allocating decoded fields.
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == DmAckJournalFields.VERSION)
        val msgId = d.long()
        val receiptKey = d.text(DmAckJournalFields.MAX_RECEIPT_BYTES)
        val device = d.text(22)
        val epoch = d.long()
        val status = when (d.int()) {
            0 -> DmAckStatus.PENDING
            1 -> DmAckStatus.CONFIRMED
            2 -> DmAckStatus.GONE
            else -> throw VaultException(VaultError.CORRUPT)
        }
        d.end()
        val value = DmAckWork(msgId, receiptKey, device, epoch, status)
        DmAckJournalFields.decoded { validate(value) }
        return value
    }
}

/** Version 1: int version, text device, long epoch, int count, then long msgId/text receiptKey.
 * Empty is a valid shape, not an initialization witness. Never sort, deduplicate or rebuild here.
 */
internal object DmAckQueueCodec {
    // A receive run of up to 100 waits here until its one ack request; room for several runs.
    const val MAX_BYTES = 65536
    const val MAX_ENTRIES = 512

    private fun stable(value: DmAckQueue): DmAckQueue {
        demand(value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        return value.copy(entries = Collections.unmodifiableList(ArrayList(value.entries)))
    }
    fun validate(value: DmAckQueue) { validateStable(stable(value)) }
    private fun validateStable(value: DmAckQueue) {
        DmAckJournalFields.device(value.device)
        DmAckJournalFields.positive(value.epoch)
        demand(value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        var previous = 0L
        val keys = HashSet<String>()
        for (entry in value.entries) {
            DmAckJournalFields.positive(entry.msgId)
            DmAckJournalFields.receiptKey(entry.receiptKey)
            demand(entry.msgId > previous && keys.add(entry.receiptKey), VaultError.INVALID)
            previous = entry.msgId
        }
    }
    fun encode(value: DmAckQueue): ByteArray {
        val owned = stable(value)
        validateStable(owned)
        return DmAckJournalFields.bounded(VaultFormat.pack {
            int(DmAckJournalFields.VERSION); text(owned.device); long(owned.epoch); int(owned.entries.size)
            for (entry in owned.entries) { long(entry.msgId); text(entry.receiptKey) }
        }, MAX_BYTES)
    }
    /** The journal is read whole several times a message and a run keeps up to a hundred
     * entries in it - each read checked every entry again. A pure function of [raw]: the last results are remembered by digest
     * (an immutable queue of immutable entries). */
    private val decoded = object : LinkedHashMap<String, DmAckQueue>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DmAckQueue>?) = size > 8
    }
    fun decode(raw: ByteArray): DmAckQueue = IntakeClock.spot("ackq") {
        demand(raw.size in 1..MAX_BYTES)
        val key = VaultFormat.hex(java.security.MessageDigest.getInstance("SHA-256").digest(raw))
        synchronized(decoded) { decoded[key] } ?: decodeOwned(raw).also { synchronized(decoded) { decoded[key] = it } }
    }
    private fun decodeOwned(raw: ByteArray): DmAckQueue {
        demand(raw.size in 1..MAX_BYTES) // Outer bound precedes parsing and any record allocation.
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == DmAckJournalFields.VERSION)
        val device = d.text(22)
        val epoch = d.long()
        val count = d.int()
        demand(count in 0..MAX_ENTRIES) // Never allocate from an unchecked wire count.
        val entries = ArrayList<DmAckEntry>(count)
        repeat(count) { entries.add(DmAckEntry(d.long(), d.text(DmAckJournalFields.MAX_RECEIPT_BYTES))) }
        d.end()
        val value = DmAckQueue(device, epoch, Collections.unmodifiableList(entries))
        DmAckJournalFields.decoded { validateStable(value) }
        return value
    }
}
