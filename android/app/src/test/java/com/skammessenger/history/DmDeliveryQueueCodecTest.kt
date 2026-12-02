package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** Pure JVM recovery-index shape tests; no storage, proof or authentication is exercised. */
class DmDeliveryQueueCodecTest {
    private val safe = 9007199254740991L
    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteBuffer.allocate(16).putInt(n).array())
    private fun queue(count: Int = 1) = DmDeliveryQueue(id(999), 1, count.toLong() + 1,
        (0 until count).map { DmDeliveryEntry(it.toLong() + 1, id(it)) })
    private fun wire(v: DmDeliveryQueue = queue(), version: Int = 1, count: Int = v.entries.size) =
        VaultFormat.pack {
            int(version); text(v.device); long(v.epoch); long(v.nextSequence); int(count)
            for (entry in v.entries) { long(entry.sequence); text(entry.logicalId) }
        }
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid delivery queue accepted") }
        catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun bad(v: DmDeliveryQueue) {
        reject(VaultError.INVALID) { DmDeliveryQueueCodec.validate(v) }
        reject(VaultError.INVALID) { DmDeliveryQueueCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(v)) }
    }
    private fun roundTrip(v: DmDeliveryQueue): ByteArray {
        DmDeliveryQueueCodec.validate(v)
        val raw = DmDeliveryQueueCodec.encode(v)
        assertArrayEquals(wire(v), raw); assertEquals(v, DmDeliveryQueueCodec.decode(raw))
        assertArrayEquals(raw, DmDeliveryQueueCodec.encode(DmDeliveryQueueCodec.decode(raw)))
        return raw
    }

    @Test fun emptyOneAnd512EntriesRoundTripByteExactlyAtNumericBoundariesAndWithGaps() {
        assertEquals(512, DmDeliveryQueueCodec.MAX_ENTRIES); assertEquals(32768, DmDeliveryQueueCodec.MAX_BYTES)
        for (count in listOf(0, 1, 512)) for (epoch in listOf(1L, 1000000000L)) {
            val v = queue(count).copy(epoch = epoch, nextSequence = safe,
                entries = (0 until count).map { i ->
                    DmDeliveryEntry(if (i == count - 1) safe - 1 else (i.toLong() + 1) * 2, id(count - i))
                })
            val raw = roundTrip(v)
            assertEquals(50 + count * 34, raw.size); assertTrue(raw.size <= DmDeliveryQueueCodec.MAX_BYTES)
            assertEquals(count, v.entries.map { it.logicalId }.toSet().size)
        }
        assertEquals(17458, roundTrip(queue(512)).size)
        val empty = roundTrip(queue(0))
        val d = VaultFormat.Decoder(empty)
        assertEquals(1, d.int()); assertEquals(id(999), d.text(22)); assertEquals(1L, d.long())
        assertEquals(1L, d.long()); assertEquals(0, d.int()); d.end()
        roundTrip(queue().copy(nextSequence = safe, entries = listOf(DmDeliveryEntry(1, id(0)))))
    }

    @Test fun epochNextAndEntryNumericsRejectOverflowZeroAndSequencesNotBelowNext() {
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, 1000000001L, safe, Long.MAX_VALUE))
            bad(queue(0).copy(epoch = n))
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, safe + 1, Long.MAX_VALUE)) {
            bad(queue(0).copy(nextSequence = n))
            bad(queue().copy(entries = listOf(DmDeliveryEntry(n, id(0)))))
        }
        bad(queue().copy(nextSequence = 1))
        bad(queue().copy(entries = listOf(DmDeliveryEntry(2, id(0)))))
        bad(queue().copy(entries = listOf(DmDeliveryEntry(3, id(0)))))
        bad(queue().copy(nextSequence = safe, entries = listOf(DmDeliveryEntry(safe, id(0)))))
    }

    @Test fun idsRequireCanonicalAlphabetLengthAndAllFourCanonicalSuffixes() {
        for (suffix in "AQgw") {
            val canonical = "_".repeat(21) + suffix
            roundTrip(queue().copy(device = canonical, entries = listOf(DmDeliveryEntry(1, canonical))))
        }
        for (invalid in listOf("", "A".repeat(21), "A".repeat(23), "A".repeat(21) + "B",
            id(0) + "=", "+" + id(0).drop(1), "/" + id(0).drop(1), " " + id(0).drop(1),
            "é" + id(0).drop(1), "\uFEFF" + id(0).drop(1), "A".repeat(21) + "\n", "\u0000" + id(0).drop(1))) {
            bad(queue().copy(device = invalid))
            bad(queue().copy(entries = listOf(DmDeliveryEntry(1, invalid))))
        }
        for (invalid in listOf("\uD800", "\uDC00")) {
            for (v in listOf(queue().copy(device = invalid),
                queue().copy(entries = listOf(DmDeliveryEntry(1, invalid))))) {
                reject(VaultError.INVALID) { DmDeliveryQueueCodec.validate(v) }
                reject(VaultError.INVALID) { DmDeliveryQueueCodec.encode(v) }
            }
        }
    }

    @Test fun orderingAndDuplicateLogicalIdsFailWithoutSortingOrRepair() {
        val v = queue(3); val before = v.entries.toList()
        bad(v.copy(entries = v.entries.reversed()))
        bad(v.copy(entries = listOf(v.entries[1], v.entries[0], v.entries[2])))
        bad(v.copy(entries = listOf(v.entries[0], v.entries[0])))
        bad(v.copy(entries = listOf(v.entries[0], v.entries[1].copy(sequence = 1))))
        bad(v.copy(entries = listOf(v.entries[0], v.entries[1], v.entries[2].copy(logicalId = id(0)))))
        assertEquals(before, v.entries)
        // Logical IDs have no independent sort requirement; sequence alone orders the entries.
        roundTrip(v.copy(entries = v.entries.mapIndexed { i, entry -> entry.copy(logicalId = id(2 - i)) }))
    }

    @Test fun cardinalityIsBoundedBeforeCopyOrDecodeAllocationAndDeclaredCountsAreExact() {
        bad(queue(513))
        val excessive = object : AbstractList<DmDeliveryEntry>() {
            override val size = 513
            override fun get(index: Int): DmDeliveryEntry = throw AssertionError("oversized input traversed")
        }
        for (validateOnly in listOf(true, false)) reject(VaultError.INVALID) {
            val v = queue(0).copy(entries = excessive)
            if (validateOnly) DmDeliveryQueueCodec.validate(v) else DmDeliveryQueueCodec.encode(v)
        }
        for (count in listOf(Int.MIN_VALUE, -1, 513, Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(queue(0), count = count)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(queue(0), count = 512)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(queue(2), count = 1)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(queue(1), count = 2)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(queue(1), count = 0)) }
    }

    @Test fun versionsTruncationsTailsAndOuterBoundsAreStrictAndInputIsNotModified() {
        for (version in listOf(Int.MIN_VALUE, -1, 0, 2, Int.MAX_VALUE, 0x01000000))
            reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(wire(version = version)) }
        for (count in listOf(0, 3)) {
            val raw = wire(queue(count)); val before = raw.copyOf()
            for (size in raw.indices) reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(raw.copyOf(size)) }
            for (tail in listOf(byteArrayOf(0), byteArrayOf(1, 2), raw))
                reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(raw + tail) }
            assertEquals(queue(count), DmDeliveryQueueCodec.decode(raw)); assertArrayEquals(before, raw)
        }
        val full = wire(queue(512))
        for (size in listOf(49, 50, 50 + 256 * 34, full.size - 4, full.size - 1))
            reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(full.copyOf(size)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(ByteArray(DmDeliveryQueueCodec.MAX_BYTES + 1)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(full.copyOf(DmDeliveryQueueCodec.MAX_BYTES)) }
        reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + full) }
    }

    @Test fun everyTextLengthAndMalformedUtf8PayloadRejectsAsCorrupt() {
        val raw = wire(queue(3)); val before = raw.copyOf()
        val offsets = listOf(4, 58, 92, 126) // device and all three logical IDs.
        for (offset in offsets) {
            assertEquals(22, ByteBuffer.wrap(raw, offset, 4).int)
            for (length in listOf(Int.MIN_VALUE, -1, 0, 23, Int.MAX_VALUE, raw.size)) {
                val altered = raw.copyOf(); ByteBuffer.wrap(altered, offset, 4).putInt(length)
                reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(altered) }
            }
            val payloads = listOf(byteArrayOf(), byteArrayOf(0xc0.toByte(), 0x80.toByte()),
                byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), byteArrayOf(0x80.toByte()),
                byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
                "null".toByteArray(), "true".toByteArray(), "[]".toByteArray(),
                ("\uFEFF" + "A".repeat(19)).toByteArray(Charsets.UTF_8))
            for (payload in payloads) {
                val altered = raw.copyOfRange(0, offset) + VaultFormat.pack { bytes(payload) } +
                    raw.copyOfRange(offset + 26, raw.size)
                reject(VaultError.CORRUPT) { DmDeliveryQueueCodec.decode(altered) }
            }
        }
        assertArrayEquals(before, raw)
    }

    @Test fun encodedAndDecodedListsAreIndependentSnapshotsAndDecodedListsCannotBeMutated() {
        val source = queue(3).entries.toMutableList(); val expected = queue(3)
        val first = DmDeliveryQueueCodec.encode(expected.copy(entries = source))
        source.reverse(); source.clear()
        val decoded = DmDeliveryQueueCodec.decode(first); first.fill(0)
        assertEquals(expected, decoded)
        rejectMutation { (decoded.entries as MutableList<DmDeliveryEntry>)[0] = DmDeliveryEntry(9, id(99)) }
        rejectMutation { (decoded.entries as MutableList<DmDeliveryEntry>).add(DmDeliveryEntry(4, id(4))) }
        rejectMutation { (decoded.entries as MutableList<DmDeliveryEntry>).removeAt(0) }
        val empty = DmDeliveryQueueCodec.decode(wire(queue(0)))
        rejectMutation { (empty.entries as MutableList<DmDeliveryEntry>).add(DmDeliveryEntry(1, id(1))) }
        val second = DmDeliveryQueueCodec.encode(decoded); val third = DmDeliveryQueueCodec.encode(decoded)
        assertNotSame(second, third); second.fill(0); assertArrayEquals(wire(expected), third)
    }

    @Test fun encodeReadsTheCallerListOnlyOnceBeforeValidationAndPacking() {
        var reads = 0
        val source = object : AbstractList<DmDeliveryEntry>() {
            override val size = 1
            override fun get(index: Int): DmDeliveryEntry {
                assertEquals(0, index); reads++
                return if (reads == 1) DmDeliveryEntry(1, id(0)) else DmDeliveryEntry(0, id(0))
            }
        }
        val raw = DmDeliveryQueueCodec.encode(queue().copy(entries = source))
        assertEquals(1, reads); assertEquals(queue(), DmDeliveryQueueCodec.decode(raw))
    }

    private fun rejectMutation(block: () -> Unit) {
        try { block(); fail("decoded entries are mutable") } catch (_: UnsupportedOperationException) {}
    }
}
