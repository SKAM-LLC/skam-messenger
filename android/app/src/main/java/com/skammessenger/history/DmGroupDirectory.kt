package com.skammessenger.history

/**
 * The groups this device pins, with when it first pinned each (2026-10-07): what lists a group that has no message yet (a
 * group just created or joined). One record per account generation (family 47), appended in the transaction that first
 * stores a group's roster head; never trimmed, as a pinned chain stays.
 */
internal data class DmGroupDirectory(val entries: List<DmGroupDirectoryEntry>)
internal data class DmGroupDirectoryEntry(val group: Long, val pinnedAt: Long)

/** Version 1: int version, int count, per entry long group, long pinnedAt (oldest pin first). */
internal object DmGroupDirectoryCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    const val MAX_GROUPS = 1000
    fun validate(value: DmGroupDirectory) {
        demand(value.entries.size <= MAX_GROUPS, VaultError.FULL)
        demand(value.entries.all { it.group in 1..SAFE && it.pinnedAt in 0..SAFE } &&
            value.entries.map { it.group }.toSet().size == value.entries.size, VaultError.INVALID)
    }
    fun encode(value: DmGroupDirectory): ByteArray {
        validate(value)
        return VaultFormat.pack { int(VERSION); int(value.entries.size); value.entries.forEach { long(it.group); long(it.pinnedAt) } }
    }
    fun decode(raw: ByteArray): DmGroupDirectory {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val count = d.int(); demand(count in 0..MAX_GROUPS)
        val entries = List(count) { DmGroupDirectoryEntry(d.long(), d.long()) }
        d.end()
        val value = DmGroupDirectory(entries)
        try { validate(value) } catch (e: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}
