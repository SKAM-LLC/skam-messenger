package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** Pure JVM tests of the membership steps a device owes (vault family 46): round trip, bounds, canonical ids, duplicates and
 * corrupt rows. No storage, transport or server claims. */
class DmGroupMembershipWorkCodecTest {
    private val safe = 9007199254740991L
    private fun b64(n: Int, size: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(size) { n.toByte() })
    private fun id(n: Int) = b64(n, 16)
    private fun account(n: Int) = b64(n, 32)
    private fun join(n: Int) = DmPendingJoin(n.toLong() + 1, id(n), 1_000L + n)
    private fun add(n: Int) = DmPendingAdd(7, account(n), id(n + 100), 500L + n)
    private fun work(joins: Int = 1, adds: Int = 1) = DmGroupMembershipWork(List(joins) { join(it) }, List(adds) { add(it) })
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid membership work accepted") } catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun wire(v: DmGroupMembershipWork, version: Int = 1, tail: Boolean = false): ByteArray = VaultFormat.pack {
        int(version); int(v.joins.size); v.joins.forEach { long(it.group); text(it.invitationId); long(it.expiresAt) }
        int(v.adds.size); v.adds.forEach { long(it.group); text(it.invitee); text(it.invitationId); long(it.sentAt) }
        if (tail) int(0)
    }
    private fun bad(v: DmGroupMembershipWork, code: VaultError = VaultError.INVALID) {
        reject(code) { DmGroupMembershipWorkCodec.validate(v) }
        reject(code) { DmGroupMembershipWorkCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmGroupMembershipWorkCodec.decode(wire(v)) }
    }

    @Test fun roundTripsEmptyOneAndFullListsAtSafeBoundariesByteExactly() {
        val values = listOf(work(0, 0), work(1, 1), work(DmGroupMembershipWorkCodec.MAX_JOINS, DmGroupMembershipWorkCodec.MAX_ADDS),
            DmGroupMembershipWork(listOf(DmPendingJoin(safe, id(1), safe)), listOf(DmPendingAdd(safe, account(2), id(3), 0))))
        for (v in values) {
            val raw = DmGroupMembershipWorkCodec.encode(v)
            assertArrayEquals(wire(v), raw)
            assertEquals(v, DmGroupMembershipWorkCodec.decode(raw))
        }
        // The same invitee may be owed in two groups, and one group may owe two invitees.
        DmGroupMembershipWorkCodec.validate(DmGroupMembershipWork(emptyList(), listOf(add(1), add(1).copy(group = 8), add(2))))
    }

    @Test fun moreStepsThanTheBoundsAreFull() {
        bad(work(DmGroupMembershipWorkCodec.MAX_JOINS + 1, 0), VaultError.FULL)
        bad(work(0, DmGroupMembershipWorkCodec.MAX_ADDS + 1), VaultError.FULL)
    }

    @Test fun malformedOrDuplicateStepsAreInvalidAndCorruptWhenStored() {
        val j = join(1); val a = add(1)
        val nonCanonical = id(1).dropLast(1) + "B"
        for (v in listOf(j.copy(group = 0), j.copy(group = safe + 1), j.copy(invitationId = nonCanonical), j.copy(invitationId = "short"),
            j.copy(expiresAt = -1)))
            bad(DmGroupMembershipWork(listOf(v), emptyList()))
        for (v in listOf(a.copy(group = 0), a.copy(invitee = account(1).dropLast(1) + "B"), a.copy(invitationId = nonCanonical),
            a.copy(sentAt = -1), a.copy(sentAt = safe + 1)))
            bad(DmGroupMembershipWork(emptyList(), listOf(v)))
        // One step per invitation to join and per invitee to add.
        bad(DmGroupMembershipWork(listOf(j, j.copy(expiresAt = 5)), emptyList()))
        bad(DmGroupMembershipWork(emptyList(), listOf(a, a.copy(invitationId = id(9)))))
    }

    @Test fun anotherVersionTrailingOrMissingBytesAreCorrupt() {
        reject(VaultError.CORRUPT) { DmGroupMembershipWorkCodec.decode(wire(work(), version = 2)) }
        reject(VaultError.CORRUPT) { DmGroupMembershipWorkCodec.decode(wire(work(), tail = true)) }
        reject(VaultError.CORRUPT) { DmGroupMembershipWorkCodec.decode(wire(work()).copyOf(10)) }
    }
}
