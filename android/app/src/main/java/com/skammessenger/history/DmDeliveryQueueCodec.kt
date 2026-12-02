package com.skammessenger.history

import java.util.Collections

internal data class DmDeliveryEntry(val sequence: Long, val logicalId: String)

/** Recovery namespace metadata only; shape grants no proof, authentication or authority.
 * Direct constructor/copy callers own their lists. The codec snapshots encode inputs and
 * returns an owned, unmodifiable list on decode. Empty is a valid structural shape.
 */
internal data class DmDeliveryQueue(
    val device: String,
    val epoch: Long,
    val nextSequence: Long,
    val entries: List<DmDeliveryEntry>
)

/** Version 1: int version, text device, long epoch/nextSequence, int count,
 * then long sequence/text logicalId. Input order is required and never repaired.
 */
internal object DmDeliveryQueueCodec {
    const val MAX_ENTRIES = 512
    const val MAX_BYTES = 32768
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private const val MAX_EPOCH = 1000000000L
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")

    private fun stable(value: DmDeliveryQueue): DmDeliveryQueue {
        demand(value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        return value.copy(entries = Collections.unmodifiableList(ArrayList(value.entries)))
    }

    fun validate(value: DmDeliveryQueue) { validateStable(stable(value)) }

    private fun validateStable(value: DmDeliveryQueue) {
        demand(ID.matches(value.device) && value.epoch in 1..MAX_EPOCH &&
            value.nextSequence in 1..SAFE && value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        var previous = 0L
        val ids = HashSet<String>()
        for (entry in value.entries) {
            demand(entry.sequence in 1..SAFE && entry.sequence > previous &&
                entry.sequence < value.nextSequence && ID.matches(entry.logicalId) &&
                ids.add(entry.logicalId), VaultError.INVALID)
            previous = entry.sequence
        }
    }

    fun encode(value: DmDeliveryQueue): ByteArray {
        val owned = stable(value)
        validateStable(owned)
        val raw = VaultFormat.pack {
            int(VERSION); text(owned.device); long(owned.epoch); long(owned.nextSequence)
            int(owned.entries.size)
            for (entry in owned.entries) { long(entry.sequence); text(entry.logicalId) }
        }
        if (raw.size !in 1..MAX_BYTES) {
            raw.fill(0)
            throw VaultException(VaultError.INVALID)
        }
        return raw
    }

    fun decode(raw: ByteArray): DmDeliveryQueue {
        demand(raw.size in 1..MAX_BYTES) // Before parsing or allocating decoded fields.
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val device = d.text(22)
        val epoch = d.long()
        val nextSequence = d.long()
        val count = d.int()
        demand(count in 0..MAX_ENTRIES) // Before allocating the entry list.
        val entries = ArrayList<DmDeliveryEntry>(count)
        repeat(count) { entries.add(DmDeliveryEntry(d.long(), d.text(22))) }
        d.end()
        val value = DmDeliveryQueue(device, epoch, nextSequence, Collections.unmodifiableList(entries))
        try { validateStable(value) }
        catch (e: VaultException) {
            if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT)
            throw e
        }
        return value
    }
}
