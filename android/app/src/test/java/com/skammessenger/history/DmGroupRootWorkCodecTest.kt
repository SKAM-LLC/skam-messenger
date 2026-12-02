package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** Pure JVM: the pending roots of groups another device of this account is in. */
class DmGroupRootWorkCodecTest {
    private fun id(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { n.toByte() })
    private fun key(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { n.toByte() })
    private val safe = 9007199254740991L
    private fun root(group: Long = 7, ids: List<String> = listOf(id(1)), owner: String = key(2)) =
        DmPendingRoot(group, "ab".repeat(32), owner, ids, 1_000)
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("accepted") } catch (e: VaultException) { assertEquals(code, e.code) }
    }

    @Test fun rootsRoundTripWithAndWithoutCards() {
        for (work in listOf(DmGroupRootWork(emptyList()), DmGroupRootWork(listOf(root(), root(8, emptyList()), root(safe, (1..4).map(::id))))))
            assertEquals(work, DmGroupRootWorkCodec.decode(DmGroupRootWorkCodec.encode(work)))
        val most = DmGroupRootWorkCodec.MAX_ROOTS
        val full = DmGroupRootWork((1..most).map { root(it.toLong()) })
        assertEquals(full, DmGroupRootWorkCodec.decode(DmGroupRootWorkCodec.encode(full)))
        reject(VaultError.FULL) { DmGroupRootWorkCodec.encode(DmGroupRootWork((1..most + 1).map { root(it.toLong()) })) }
    }

    @Test fun malformedRootsAreRefusedAndDamagedBytesAreCorrupt() {
        for (bad in listOf(root(0), root(ids = (1..5).map(::id)), root(ids = listOf(id(1), id(1))), root(ids = listOf("not an id")),
                root(owner = "not a key"), root().copy(genesis = "AB".repeat(32)), root().copy(expiresAt = -1)))
            reject(VaultError.INVALID) { DmGroupRootWorkCodec.encode(DmGroupRootWork(listOf(bad))) }
        reject(VaultError.INVALID) { DmGroupRootWorkCodec.encode(DmGroupRootWork(listOf(root(), root()))) }
        val raw = DmGroupRootWorkCodec.encode(DmGroupRootWork(listOf(root())))
        reject(VaultError.CORRUPT) { DmGroupRootWorkCodec.decode(raw.copyOf(raw.size - 1)) }
        reject(VaultError.CORRUPT) { DmGroupRootWorkCodec.decode(raw + byteArrayOf(0)) }
        reject(VaultError.CORRUPT) { DmGroupRootWorkCodec.decode(byteArrayOf(0, 0, 0, 2) + raw.copyOfRange(4, raw.size)) }
    }
}
