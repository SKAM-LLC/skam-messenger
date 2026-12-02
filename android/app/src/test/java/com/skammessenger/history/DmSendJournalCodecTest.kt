package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** Pure JVM metadata tests: no storage, native crypto, transport or recipient delivery claims. */
class DmSendJournalCodecTest {
    private val safe = 9007199254740991L
    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(16) { n.toByte() })
    private val work get() = DmSendWork(id(0), id(1), 1, "a".repeat(64), 1,
        listOf(DmSendAdmission(1, 0)))
    private fun queue(count: Int = 1) = DmSendQueue(id(1), 1, count.toLong() + 1,
        (0 until count).map { DmSendEntry(it.toLong() + 1, id(it)) })

    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid send journal accepted") }
        catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun workWire(v: DmSendWork = work, version: Int = 1,
                         count: Int = v.admissions.size): ByteArray = VaultFormat.pack {
        int(version); text(v.logicalId); text(v.device); long(v.epoch); text(v.manifestDigest)
        long(v.sequence); int(count)
        for (admission in v.admissions) {
            int(if (admission == null) 0 else 1)
            if (admission != null) { long(admission.msgId); long(admission.at) }
        }
    }
    private fun queueWire(v: DmSendQueue = queue(), version: Int = 1,
                          count: Int = v.entries.size): ByteArray = VaultFormat.pack {
        int(version); text(v.device); long(v.epoch); long(v.nextSequence); int(count)
        v.entries.forEach { long(it.sequence); text(it.logicalId) }
    }
    private fun bad(v: DmSendWork) {
        reject(VaultError.INVALID) { DmSendWorkCodec.validate(v) }
        reject(VaultError.INVALID) { DmSendWorkCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(workWire(v)) }
    }
    private fun bad(v: DmSendQueue) {
        reject(VaultError.INVALID) { DmSendQueueCodec.validate(v) }
        reject(VaultError.INVALID) { DmSendQueueCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmSendQueueCodec.decode(queueWire(v)) }
    }

    @Test fun workRoundTripsOneAnd63PositionsPartialAndCompleteAtSafeBoundariesByteExactly() {
        assertEquals(4096, DmSendWorkCodec.MAX_BYTES)
        for (count in listOf(1, 63)) for (mode in 0..2)
            for (epoch in listOf(1L, safe)) for (sequence in listOf(1L, safe)) {
                val admissions = (0 until count).map { i ->
                    if (mode == 0 || (mode == 1 && i % 2 == 0)) null
                    else DmSendAdmission(if (i == count - 1) safe else i.toLong() + 1,
                        if (i % 2 == 0) 0 else safe)
                }
                val v = work.copy(epoch = epoch, sequence = sequence, admissions = admissions)
                DmSendWorkCodec.validate(v)
                assertEquals(mode == 2, v.complete)
                val raw = DmSendWorkCodec.encode(v)
                assertEquals(144 + count * 4 + admissions.count { it != null } * 16, raw.size)
                assertTrue(raw.size <= DmSendWorkCodec.MAX_BYTES)
                assertArrayEquals(workWire(v), raw)
                val decoded = DmSendWorkCodec.decode(raw)
                assertEquals(v, decoded); assertEquals(v.complete, decoded.complete)
                assertArrayEquals(raw, DmSendWorkCodec.encode(decoded))
            }
        // Admissions need not be sorted by server msgId; their positions belong to the manifest.
        val v = work.copy(admissions = listOf(DmSendAdmission(safe, 0), null, DmSendAdmission(1, safe)))
        assertEquals(v, DmSendWorkCodec.decode(DmSendWorkCodec.encode(v)))
        assertFalse(v.complete)
        val zeroAt = work.copy(admissions = listOf(DmSendAdmission(safe, 0)))
        assertEquals(zeroAt, DmSendWorkCodec.decode(DmSendWorkCodec.encode(zeroAt)))
    }

    @Test fun queuesRoundTripEmptyOneAnd128EntriesWithGapsAndLargestUsableSequence() {
        assertEquals(16384, DmSendQueueCodec.MAX_BYTES)
        for (count in listOf(0, 1, 128)) for (epoch in listOf(1L, safe)) {
            val base = queue(count)
            val v = base.copy(epoch = epoch, nextSequence = safe,
                entries = base.entries.mapIndexed { i, entry ->
                    entry.copy(sequence = if (i == count - 1) safe - 1 else (i.toLong() + 1) * 2)
                })
            DmSendQueueCodec.validate(v)
            val raw = DmSendQueueCodec.encode(v)
            assertEquals(50 + count * 34, raw.size)
            assertTrue(raw.size <= DmSendQueueCodec.MAX_BYTES)
            assertArrayEquals(queueWire(v), raw)
            assertEquals(v, DmSendQueueCodec.decode(raw))
            assertArrayEquals(raw, DmSendQueueCodec.encode(DmSendQueueCodec.decode(raw)))
        }
        val empty = queue(0) // nextSequence == 1 is legal only with no positive earlier entries.
        assertEquals(empty, DmSendQueueCodec.decode(DmSendQueueCodec.encode(empty)))
    }

    @Test fun workRejectsInvalidNumericsAndRepeatedNonNullMsgIdsEvenSeparatedByNulls() {
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, safe + 1, Long.MAX_VALUE)) {
            bad(work.copy(epoch = n)); bad(work.copy(sequence = n))
            bad(work.copy(admissions = listOf(DmSendAdmission(n, 0))))
        }
        for (n in listOf(Long.MIN_VALUE, -1L, safe + 1, Long.MAX_VALUE))
            bad(work.copy(admissions = listOf(DmSendAdmission(1, n))))
        bad(work.copy(admissions = listOf(DmSendAdmission(1, 0), DmSendAdmission(1, 0))))
        bad(work.copy(admissions = listOf(DmSendAdmission(1, 0), null, DmSendAdmission(1, safe))))
        val nulls = work.copy(admissions = List(63) { null })
        assertFalse(DmSendWorkCodec.decode(DmSendWorkCodec.encode(nulls)).complete)
    }

    @Test fun queueRequiresPositiveSafeEpochNextAndSequencesStrictlyBelowNext() {
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, safe + 1, Long.MAX_VALUE)) {
            bad(queue().copy(epoch = n)); bad(queue().copy(nextSequence = n))
            bad(queue().copy(entries = listOf(DmSendEntry(n, id(0)))))
        }
        bad(queue().copy(nextSequence = 1))
        bad(queue().copy(entries = listOf(DmSendEntry(2, id(0)))))
        bad(queue().copy(entries = listOf(DmSendEntry(3, id(0)))))
        bad(queue().copy(nextSequence = safe, entries = listOf(DmSendEntry(safe, id(0)))))
    }

    @Test fun idsAndDigestRejectNoncanonicalTextAndAcceptAllCanonicalSuffixes() {
        val invalidIds = listOf("", "A".repeat(21), "A".repeat(23), "A".repeat(21) + "B",
            id(0) + "=", "+" + id(0).drop(1), "/" + id(0).drop(1), " " + id(0).drop(1),
            "é" + id(0).drop(1), "\uFEFF" + id(0).drop(1), "A".repeat(21) + "\n")
        for (invalid in invalidIds) {
            bad(work.copy(logicalId = invalid)); bad(work.copy(device = invalid))
            bad(queue().copy(device = invalid))
            bad(queue().copy(entries = listOf(DmSendEntry(1, invalid))))
        }
        for (invalid in listOf("", "a".repeat(63), "a".repeat(65), "A".repeat(64),
            "g".repeat(64), " " + "a".repeat(63), "a".repeat(63) + "\n",
            "\uFEFF" + "a".repeat(63), "é".repeat(64))) bad(work.copy(manifestDigest = invalid))
        for (suffix in "AQgw") {
            val canonical = "_".repeat(21) + suffix
            val v = work.copy(logicalId = canonical, device = canonical, manifestDigest = "0123456789abcdef".repeat(4))
            assertEquals(v, DmSendWorkCodec.decode(DmSendWorkCodec.encode(v)))
            val q = queue().copy(device = canonical, entries = listOf(DmSendEntry(1, canonical)))
            assertEquals(q, DmSendQueueCodec.decode(DmSendQueueCodec.encode(q)))
        }
        for (v in listOf(work.copy(logicalId = "\uD800"), work.copy(device = "\uD800"),
            work.copy(manifestDigest = "\uD800"))) {
            reject(VaultError.INVALID) { DmSendWorkCodec.encode(v) }
        }
    }

    @Test fun countsOrderingAndDuplicateLogicalIdsAreRejectedWithoutRepair() {
        bad(work.copy(admissions = emptyList()))
        bad(work.copy(admissions = List(64) { null }))
        bad(queue(129))
        for (count in listOf(Int.MIN_VALUE, -1, 0, 64, Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(workWire(count = count)) }
        for (count in listOf(Int.MIN_VALUE, -1, 129, Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmSendQueueCodec.decode(queueWire(count = count)) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(workWire(count = 2)) }
        reject(VaultError.CORRUPT) { DmSendQueueCodec.decode(queueWire(queue(0), count = 1)) }
        reject(VaultError.CORRUPT) { DmSendQueueCodec.decode(queueWire(count = 0)) }
        val base = queue(3)
        bad(base.copy(entries = base.entries.reversed()))
        bad(base.copy(entries = listOf(base.entries[1], base.entries[0], base.entries[2])))
        bad(base.copy(entries = listOf(base.entries[0], base.entries[0])))
        bad(base.copy(entries = listOf(base.entries[0], base.entries[1].copy(sequence = 1))))
        bad(base.copy(entries = listOf(base.entries[0], base.entries[1].copy(logicalId = base.entries[0].logicalId))))
        assertEquals(listOf(1L, 2L, 3L), base.entries.map { it.sequence })
    }

    @Test fun versionsAndAdmissionFlagsMustBeExactBigEndianIntegers() {
        for (version in listOf(Int.MIN_VALUE, -1, 0, 2, Int.MAX_VALUE)) {
            reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(workWire(version = version)) }
            reject(VaultError.CORRUPT) { DmSendQueueCodec.decode(queueWire(version = version)) }
        }
        val header = workWire(work.copy(admissions = emptyList()), count = 1)
        for (flag in listOf(Int.MIN_VALUE, -1, 2, Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + VaultFormat.pack {
                int(flag); long(1); long(0)
            }) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + VaultFormat.pack { int(1) }) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + VaultFormat.pack { int(1); long(1) }) }
        // Payload behind a zero flag must not be interpreted as an admission.
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + VaultFormat.pack { int(0); long(1); long(0) }) }
        for (label in listOf("0", "1", "true", "null"))
            reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + VaultFormat.pack { text(label) }) }
        for (flag in listOf(byteArrayOf(0), byteArrayOf(1)))
            reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(header + flag) }
    }

    /** Version 2 wire: per target 0 pending, 1 admitted (msgId, at), 2 refused (reason). */
    private fun refusedWire(v: DmSendWork, version: Int = 2): ByteArray = VaultFormat.pack {
        int(version); text(v.logicalId); text(v.device); long(v.epoch); text(v.manifestDigest)
        long(v.sequence); int(v.admissions.size)
        for ((i, admission) in v.admissions.withIndex()) {
            val refusal = v.refusal(i)
            int(if (admission != null) 1 else if (refusal != null) 2 else 0)
            if (admission != null) { long(admission.msgId); long(admission.at) }
            if (refusal != null) text(refusal)
        }
    }

    @Test fun refusedTargetsRoundTripAsVersionTwoAndWorkWithoutAnyKeepsItsVersionOneBytes() {
        val pending = work.copy(admissions = listOf(null, DmSendAdmission(5, 6), null))
        val v1 = DmSendWorkCodec.encode(pending)
        assertArrayEquals(workWire(pending), v1)
        assertEquals(emptyList<String?>(), DmSendWorkCodec.decode(v1).refusals)
        val refused = pending.refused(0, "Interaction unavailable")
        assertEquals(listOf("Interaction unavailable", null, null), refused.refusals)
        assertFalse(refused.settled); assertFalse(refused.complete)
        val raw = DmSendWorkCodec.encode(refused)
        assertEquals(2, ByteBuffer.wrap(raw, 0, 4).int); assertArrayEquals(refusedWire(refused), raw)
        val decoded = DmSendWorkCodec.decode(raw)
        assertEquals(refused, decoded); assertArrayEquals(raw, DmSendWorkCodec.encode(decoded))
        // Every target admitted or refused: settled, though not complete (not every target admitted).
        val settled = refused.refused(2, "Recipient device unavailable")
        assertTrue(settled.settled); assertFalse(settled.complete)
        assertEquals(settled, DmSendWorkCodec.decode(DmSendWorkCodec.encode(settled)))
        val all = work.copy(admissions = listOf(null)).refused(0, "Recipient not found")
        assertTrue(all.settled); assertEquals(all, DmSendWorkCodec.decode(DmSendWorkCodec.encode(all)))
        // One canonical form: no refusal is the empty list; a refusal never sits beside an admission; printable ASCII only.
        fun badRefusal(v: DmSendWork, wire: Boolean = true) {
            reject(VaultError.INVALID) { DmSendWorkCodec.validate(v) }
            reject(VaultError.INVALID) { DmSendWorkCodec.encode(v) }
            if (wire) reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(refusedWire(v)) }
        }
        badRefusal(pending.copy(refusals = listOf(null, null, null)))
        badRefusal(pending.copy(refusals = listOf("Interaction unavailable")), wire = false)
        badRefusal(pending.copy(refusals = listOf(null, "Interaction unavailable", null)))
        for (reason in listOf("", "x".repeat(121), "отказ", "line\nbreak")) badRefusal(pending.refused(0, reason))
        assertEquals(pending.refused(0, "x".repeat(120)), DmSendWorkCodec.decode(DmSendWorkCodec.encode(pending.refused(0, "x".repeat(120)))))
        // A version 2 work without a refusal, or a refusal in version 1, is corrupt.
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(refusedWire(pending)) }
        reject(VaultError.CORRUPT) { DmSendWorkCodec.decode(refusedWire(refused, version = 1)) }
    }

    @Test fun truncationsTrailingBytesOuterBoundsAndBomRejectWithoutChangingInput() {
        fun check(raw: ByteArray, maximum: Int, decode: (ByteArray) -> Unit) {
            val original = raw.copyOf()
            for (size in raw.indices) reject(VaultError.CORRUPT) { decode(raw.copyOf(size)) }
            for (tail in listOf(byteArrayOf(0), byteArrayOf(1, 2), raw))
                reject(VaultError.CORRUPT) { decode(raw + tail) }
            reject(VaultError.CORRUPT) { decode(ByteArray(maximum + 1)) }
            reject(VaultError.CORRUPT) { decode(raw.copyOf(maximum)) }
            reject(VaultError.CORRUPT) { decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + raw) }
            decode(raw); assertArrayEquals(original, raw)
        }
        check(workWire(work.copy(admissions = listOf(null, DmSendAdmission(1, 0), null))),
            DmSendWorkCodec.MAX_BYTES) { DmSendWorkCodec.decode(it) }
        check(workWire(work.copy(admissions = List(63) { DmSendAdmission(it.toLong() + 1, safe) })),
            DmSendWorkCodec.MAX_BYTES) { DmSendWorkCodec.decode(it) }
        for (count in listOf(0, 1, 128))
            check(queueWire(queue(count)), DmSendQueueCodec.MAX_BYTES) { DmSendQueueCodec.decode(it) }
    }

    @Test fun textLengthPrefixesMalformedUtf8EmbeddedBomAndWrongTypesAreStrict() {
        fun check(raw: ByteArray, isWork: Boolean, decode: (ByteArray) -> Unit) {
            val scan = ByteBuffer.wrap(raw)
            val offsets = ArrayList<Int>()
            fun text() { offsets.add(scan.position()); val n = scan.int; scan.position(scan.position() + n) }
            assertEquals(1, scan.int)
            if (isWork) {
                text(); text(); scan.long; text(); scan.long
                repeat(scan.int) { if (scan.int == 1) { scan.long; scan.long } }
            } else {
                text(); scan.long; scan.long; repeat(scan.int) { scan.long; text() }
            }
            assertEquals(3, offsets.size); assertFalse(scan.hasRemaining())
            for (offset in offsets) {
                val length = ByteBuffer.wrap(raw, offset, 4).int
                val before = raw.copyOfRange(0, offset)
                val after = raw.copyOfRange(offset + 4 + length, raw.size)
                for (n in listOf(Int.MIN_VALUE, -1, Int.MAX_VALUE, length + 1)) {
                    val changed = raw.copyOf(); ByteBuffer.wrap(changed, offset, 4).putInt(n)
                    reject(VaultError.CORRUPT) { decode(changed) }
                }
                val embeddedBom = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) +
                    raw.copyOfRange(offset + 7, offset + 4 + length)
                for (payload in listOf(byteArrayOf(), byteArrayOf(0xc0.toByte(), 0x80.toByte()),
                    byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), embeddedBom,
                    byteArrayOf(0, 0, 0, 1), "null".toByteArray(), "true".toByteArray(), "[]".toByteArray())) {
                    reject(VaultError.CORRUPT) { decode(before + VaultFormat.pack { bytes(payload) } + after) }
                }
            }
        }
        check(workWire(), true) { DmSendWorkCodec.decode(it) }
        check(queueWire(queue(2)), false) { DmSendQueueCodec.decode(it) }
    }

    @Test fun encodedListsAreSnapshotsAndDecodedListsAreOwnedAndUnmodifiableIncludingNullPositions() {
        val inputAdmissions = mutableListOf<DmSendAdmission?>(null, DmSendAdmission(2, safe))
        val expectedWork = work.copy(admissions = inputAdmissions.toList())
        val rawWork = DmSendWorkCodec.encode(work.copy(admissions = inputAdmissions))
        inputAdmissions.clear()
        val decodedWork = DmSendWorkCodec.decode(rawWork)
        rawWork.fill(0); assertEquals(expectedWork, decodedWork); assertFalse(decodedWork.complete)
        try { (decodedWork.admissions as MutableList<DmSendAdmission?>)[0] = DmSendAdmission(1, 0)
            fail("decoded admissions allow replacement") } catch (_: UnsupportedOperationException) {}
        try { (decodedWork.admissions as MutableList<DmSendAdmission?>).add(null)
            fail("decoded admissions allow append") } catch (_: UnsupportedOperationException) {}

        val inputEntries = queue(2).entries.toMutableList()
        val rawQueue = DmSendQueueCodec.encode(queue(2).copy(entries = inputEntries))
        inputEntries.reverse(); inputEntries.clear()
        val decodedQueue = DmSendQueueCodec.decode(rawQueue)
        rawQueue.fill(0); assertEquals(queue(2), decodedQueue)
        try { (decodedQueue.entries as MutableList<DmSendEntry>).removeAt(0)
            fail("decoded entries allow removal") } catch (_: UnsupportedOperationException) {}
        val empty = DmSendQueueCodec.decode(DmSendQueueCodec.encode(queue(0)))
        try { (empty.entries as MutableList<DmSendEntry>).add(DmSendEntry(1, id(0)))
            fail("empty decoded entries allow append") } catch (_: UnsupportedOperationException) {}
    }
}