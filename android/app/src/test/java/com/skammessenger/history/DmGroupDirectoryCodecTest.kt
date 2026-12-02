package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

/** Pure JVM tests of the list of pinned groups (vault family 47): round trip, bounds, duplicates and corrupt rows. */
class DmGroupDirectoryCodecTest {
    private val safe = 9007199254740991L
    private fun directory(count: Int) = DmGroupDirectory(List(count) { DmGroupDirectoryEntry(it.toLong() + 1, 1_000L + it) })
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid group directory accepted") } catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun wire(v: DmGroupDirectory, version: Int = 1, tail: Boolean = false): ByteArray = VaultFormat.pack {
        int(version); int(v.entries.size); v.entries.forEach { long(it.group); long(it.pinnedAt) }
        if (tail) int(0)
    }
    private fun bad(v: DmGroupDirectory, code: VaultError = VaultError.INVALID) {
        reject(code) { DmGroupDirectoryCodec.validate(v) }
        reject(code) { DmGroupDirectoryCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmGroupDirectoryCodec.decode(wire(v)) }
    }

    @Test fun roundTripsEmptyOneAndFullListsAtSafeBoundariesByteExactly() {
        for (v in listOf(directory(0), directory(1), directory(DmGroupDirectoryCodec.MAX_GROUPS),
            DmGroupDirectory(listOf(DmGroupDirectoryEntry(safe, safe), DmGroupDirectoryEntry(1, 0))))) {
            val raw = DmGroupDirectoryCodec.encode(v)
            assertArrayEquals(wire(v), raw)
            assertEquals(v, DmGroupDirectoryCodec.decode(raw))
        }
    }

    @Test fun moreGroupsThanTheBoundAreFull() = bad(directory(DmGroupDirectoryCodec.MAX_GROUPS + 1), VaultError.FULL)

    @Test fun aGroupListedTwiceOrOutOfRangeIsInvalidAndCorruptWhenStored() {
        bad(DmGroupDirectory(listOf(DmGroupDirectoryEntry(7, 1), DmGroupDirectoryEntry(7, 2))))
        for (entry in listOf(DmGroupDirectoryEntry(0, 1), DmGroupDirectoryEntry(safe + 1, 1), DmGroupDirectoryEntry(7, -1), DmGroupDirectoryEntry(7, safe + 1)))
            bad(DmGroupDirectory(listOf(entry)))
    }

    @Test fun anotherVersionTrailingOrMissingBytesAreCorrupt() {
        reject(VaultError.CORRUPT) { DmGroupDirectoryCodec.decode(wire(directory(2), version = 2)) }
        reject(VaultError.CORRUPT) { DmGroupDirectoryCodec.decode(wire(directory(2), tail = true)) }
        reject(VaultError.CORRUPT) { DmGroupDirectoryCodec.decode(wire(directory(2)).copyOf(12)) }
    }
}
