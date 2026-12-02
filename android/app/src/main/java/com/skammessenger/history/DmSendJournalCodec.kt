package com.skammessenger.history

import java.util.Collections

/** Server admission only; neither recipient persistence nor delivery/ACK evidence. */
internal data class DmSendAdmission(val msgId: Long, val at: Long)

/** Direct constructor/copy callers own their input list. The codec takes a bounded defensive
 * copy when encoding and returns an owned, unmodifiable list when decoding.
 */
internal data class DmSendWork(
    val logicalId: String,
    val device: String,
    val epoch: Long,
    val manifestDigest: String,
    val sequence: Long,
    val admissions: List<DmSendAdmission?>,
    /** Empty while no target was refused; else per target (manifest order) the server's final refusal (its exact text: the
     * account is gone or refuses this one, the device is no longer active), null while admitted or pending. Never an
     * admission, a delivery or a receipt. */
    val refusals: List<String?> = emptyList()
) {
    val complete: Boolean get() = admissions.all { it != null }
    fun refusal(index: Int): String? = refusals.getOrNull(index)
    /** Nothing left to send: every target admitted, or refused for good. */
    val settled: Boolean get() = admissions.indices.all { admissions[it] != null || refusal(it) != null }
    /** This work with target [index] refused for good ([reason]). */
    fun refused(index: Int, reason: String): DmSendWork =
        copy(refusals = List(admissions.size) { if (it == index) reason else refusal(it) })
}

internal data class DmSendEntry(val sequence: Long, val logicalId: String)
/** Empty is a valid shape, not an initialization witness. No storage or scope admission here. */
internal data class DmSendQueue(
    val device: String,
    val epoch: Long,
    val nextSequence: Long,
    val entries: List<DmSendEntry>
)

private object DmSendJournalFields {
    const val VERSION = 1
    const val SAFE = 9007199254740991L
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val DIGEST = Regex("[0-9a-f]{64}")
    /** A server refusal as kept: printable ASCII, as the server words it. */
    val REFUSAL = Regex("[ -~]{1,120}")

    fun positive(value: Long) { demand(value in 1..SAFE, VaultError.INVALID) }
    fun id(value: String) { demand(ID.matches(value), VaultError.INVALID) }
    fun digest(value: String) { demand(DIGEST.matches(value), VaultError.INVALID) }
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

/** Version 1: int version, text logicalId, text device, long epoch, text manifestDigest,
 * long sequence, int count; then int admitted (exactly 0/1), and long msgId/at only for 1.
 * Version 2 (2026-10-07, written only when a target was refused): the same, with int state 0 pending, 1 admitted
 * (long msgId/at) or 2 refused (text reason). A work without refusals keeps its exact version 1 bytes.
 * Admission positions retain manifest order; there is no sorting, repair or authentication.
 */
internal object DmSendWorkCodec {
    const val MAX_BYTES = 4096
    const val MAX_ADMISSIONS = 63

    private const val REFUSED_VERSION = 2
    private fun stable(value: DmSendWork): DmSendWork {
        demand(value.admissions.size in 1..MAX_ADMISSIONS && refusalShape(value), VaultError.INVALID)
        return value.copy(admissions = Collections.unmodifiableList(ArrayList(value.admissions)),
            refusals = Collections.unmodifiableList(ArrayList(value.refusals)))
    }
    /** No refusal is an empty list (one canonical form); otherwise one position per target and at least one refusal. */
    private fun refusalShape(value: DmSendWork) = value.refusals.isEmpty() ||
        value.refusals.size == value.admissions.size && value.refusals.any { it != null }
    fun validate(value: DmSendWork) { validateStable(stable(value)) }
    private fun validateStable(value: DmSendWork) {
        DmSendJournalFields.id(value.logicalId)
        DmSendJournalFields.id(value.device)
        DmSendJournalFields.positive(value.epoch)
        DmSendJournalFields.digest(value.manifestDigest)
        DmSendJournalFields.positive(value.sequence)
        demand(value.admissions.size in 1..MAX_ADMISSIONS && refusalShape(value), VaultError.INVALID)
        for ((index, refusal) in value.refusals.withIndex()) if (refusal != null)
            demand(DmSendJournalFields.REFUSAL.matches(refusal) && value.admissions[index] == null, VaultError.INVALID)
        val ids = HashSet<Long>()
        for (admission in value.admissions) {
            if (admission == null) continue
            DmSendJournalFields.positive(admission.msgId)
            demand(admission.at in 0..DmSendJournalFields.SAFE && ids.add(admission.msgId), VaultError.INVALID)
        }
    }
    fun encode(value: DmSendWork): ByteArray {
        val owned = stable(value)
        validateStable(owned)
        val refused = owned.refusals.isNotEmpty()
        return DmSendJournalFields.bounded(VaultFormat.pack {
            int(if (refused) REFUSED_VERSION else DmSendJournalFields.VERSION)
            text(owned.logicalId); text(owned.device); long(owned.epoch); text(owned.manifestDigest)
            long(owned.sequence); int(owned.admissions.size)
            for ((index, admission) in owned.admissions.withIndex()) {
                val refusal = owned.refusal(index)
                int(if (admission != null) 1 else if (refusal != null) 2 else 0)
                if (admission != null) { long(admission.msgId); long(admission.at) }
                if (refusal != null) text(refusal)
            }
        }, MAX_BYTES)
    }
    fun decode(raw: ByteArray): DmSendWork {
        demand(raw.size in 1..MAX_BYTES) // Bound input before parsing or allocating decoded fields.
        val d = VaultFormat.Decoder(raw)
        val version = d.int()
        demand(version == DmSendJournalFields.VERSION || version == REFUSED_VERSION)
        val logicalId = d.text(22)
        val device = d.text(22)
        val epoch = d.long()
        val manifestDigest = d.text(64)
        val sequence = d.long()
        val count = d.int()
        demand(count in 1..MAX_ADMISSIONS) // Check before allocating the list.
        val admissions = ArrayList<DmSendAdmission?>(count)
        val refusals = ArrayList<String?>(count)
        repeat(count) {
            when (d.int()) {
                0 -> { admissions.add(null); refusals.add(null) }
                1 -> { admissions.add(DmSendAdmission(d.long(), d.long())); refusals.add(null) }
                2 -> { demand(version == REFUSED_VERSION); admissions.add(null); refusals.add(d.text(120)) }
                else -> throw VaultException(VaultError.CORRUPT)
            }
        }
        d.end()
        // A version 2 work holds a refusal: one without any is written as version 1 only.
        demand(version == DmSendJournalFields.VERSION || refusals.any { it != null })
        val value = DmSendWork(logicalId, device, epoch, manifestDigest, sequence, Collections.unmodifiableList(admissions),
            if (version == DmSendJournalFields.VERSION) emptyList() else Collections.unmodifiableList(refusals))
        DmSendJournalFields.decoded { validateStable(value) }
        return value
    }
}

/** Version 1: int version, text device, long epoch, long nextSequence, int count;
 * then long sequence/text logicalId. Canonical order is required and never repaired.
 */
internal object DmSendQueueCodec {
    const val MAX_BYTES = 16384
    const val MAX_ENTRIES = 128

    private fun stable(value: DmSendQueue): DmSendQueue {
        demand(value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        return value.copy(entries = Collections.unmodifiableList(ArrayList(value.entries)))
    }
    fun validate(value: DmSendQueue) { validateStable(stable(value)) }
    private fun validateStable(value: DmSendQueue) {
        DmSendJournalFields.id(value.device)
        DmSendJournalFields.positive(value.epoch)
        DmSendJournalFields.positive(value.nextSequence)
        demand(value.entries.size in 0..MAX_ENTRIES, VaultError.INVALID)
        var previous = 0L
        val ids = HashSet<String>()
        for (entry in value.entries) {
            DmSendJournalFields.positive(entry.sequence)
            DmSendJournalFields.id(entry.logicalId)
            demand(entry.sequence > previous && entry.sequence < value.nextSequence &&
                ids.add(entry.logicalId), VaultError.INVALID)
            previous = entry.sequence
        }
    }
    fun encode(value: DmSendQueue): ByteArray {
        val owned = stable(value)
        validateStable(owned)
        return DmSendJournalFields.bounded(VaultFormat.pack {
            int(DmSendJournalFields.VERSION); text(owned.device); long(owned.epoch)
            long(owned.nextSequence); int(owned.entries.size)
            for (entry in owned.entries) { long(entry.sequence); text(entry.logicalId) }
        }, MAX_BYTES)
    }
    fun decode(raw: ByteArray): DmSendQueue {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == DmSendJournalFields.VERSION)
        val device = d.text(22)
        val epoch = d.long()
        val nextSequence = d.long()
        val count = d.int()
        demand(count in 0..MAX_ENTRIES)
        val entries = ArrayList<DmSendEntry>(count)
        repeat(count) { entries.add(DmSendEntry(d.long(), d.text(22))) }
        d.end()
        val value = DmSendQueue(device, epoch, nextSequence, Collections.unmodifiableList(entries))
        DmSendJournalFields.decoded { validateStable(value) }
        return value
    }
}