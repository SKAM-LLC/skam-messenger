package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

class HistoryMigrationCodecTest {
    private val source=HistoryMigrationSource.MESSAGES
    private fun inventory(pages:List<ByteArray> = listOf("first".toByteArray(),"second".toByteArray())):HistoryMigrationInventory =
        HistoryMigrationInventory("a".repeat(64),HistoryMigrationSource.values().map { s ->
            val items=if(s==source)pages else emptyList()
            var digest=MigrationCodec.initial(s)
            items.forEachIndexed { i,b -> digest=MigrationCodec.advance(s,digest,i,b) }
            MigrationSourceInventory(s,items.size,items.sumOf { it.size.toLong() },digest)
        })
    private fun reject(block:()->Unit) {
        try { block();fail("accepted invalid migration data") } catch(_:VaultException) { }
    }
    @Test fun inventoryCopiesCallerBuffersAndKeepsExplicitEmptySections() {
        val inv=inventory();val frozen=inv.frozen()
        inv.sources.first().digest.fill(0)
        assertFalse(VaultFormat.equal(inv.sources.first().digest,frozen.sources.first().digest))
        assertEquals(HistoryMigrationSource.values().size,frozen.sources.size)
        assertEquals(0,frozen.sources.last().chunks)
        assertArrayEquals(MigrationCodec.inventory(frozen),MigrationCodec.inventory(frozen.frozen()))
    }
    @Test fun orderSourceAndChunkBoundariesChangeDigest() {
        val initial=MigrationCodec.initial(source)
        val a=MigrationCodec.advance(source,initial,0,"ab".toByteArray())
        assertFalse(VaultFormat.equal(a,MigrationCodec.advance(HistoryMigrationSource.GROUP_KEYS,initial,0,"ab".toByteArray())))
        assertFalse(VaultFormat.equal(a,MigrationCodec.advance(source,initial,1,"ab".toByteArray())))
        val b=MigrationCodec.advance(source,MigrationCodec.advance(source,initial,0,"a".toByteArray()),1,"b".toByteArray())
        assertFalse(VaultFormat.equal(a,b))
    }
    @Test fun missingDuplicateReorderedAndUnknownSourceFail() {
        val inv=inventory()
        reject { inv.copy(sources=inv.sources.dropLast(1)).frozen() }
        reject { inv.copy(sources=listOf(inv.sources[0])+inv.sources.dropLast(1)).frozen() }
        reject { inv.copy(sources=inv.sources.reversed()).frozen() }
        reject { HistoryMigrationSource.fromWire(11) } // Reserved Olm state is not an exportable legacy source.
    }
    @Test fun zeroChunksRequireZeroBytesAndCanonicalEmptyDigest() {
        val inv=inventory(emptyList())
        reject { inv.copy(sources=inv.sources.map { it.copy(bytes=1) }).frozen() }
        reject { inv.copy(sources=inv.sources.map { it.copy(digest=ByteArray(32)) }).frozen() }
        assertEquals(0,inv.frozen().sources.sumOf { it.chunks })
    }
    @Test fun chunkDecoderRejectsTruncationTrailingBytesAndWrongIndex() {
        val raw=MigrationCodec.chunk(source,0,"fixture".toByteArray())
        assertArrayEquals("fixture".toByteArray(),MigrationCodec.decodeChunk(raw,source,0))
        reject { MigrationCodec.decodeChunk(raw.copyOf(raw.size-1),source,0) }
        reject { MigrationCodec.decodeChunk(raw+byteArrayOf(0),source,0) }
        reject { MigrationCodec.decodeChunk(raw,source,1) }
        reject { MigrationCodec.decodeChunk(raw,HistoryMigrationSource.GROUP_KEYS,0) }
    }
    @Test fun strictBoundsBeforeUntrustedLengthsAreAllocated() {
        reject { MigrationCodec.chunk(source,0,byteArrayOf()) }
        reject { MigrationCodec.chunk(source,0,ByteArray(MigrationCodec.MAX_CHUNK+1)) }
        reject { MigrationCodec.chunk(source,-1,byteArrayOf(1)) }
        val raw=MigrationCodec.chunk(source,0,byteArrayOf(1))
        java.nio.ByteBuffer.wrap(raw).putInt(16,Int.MAX_VALUE)
        reject { MigrationCodec.decodeChunk(raw,source,0) }
        val inv=inventory()
        reject { inv.copy(sources=inv.sources.map { it.copy(chunks=Int.MAX_VALUE) }).frozen() }
    }
    @Test fun stateRoundtripNeverPermitsReceiptsOrRetirement() {
        val state=MigrationCodec.fresh(inventory(),"b".repeat(64))
        val decoded=MigrationCodec.decode(MigrationCodec.encode(state))
        assertEquals(HistoryMigrationPhase.STAGING,decoded.phase)
        assertFalse(decoded.progress().serverDeletionEligible)
        assertFalse(decoded.progress().legacyRetirementAllowed)
    }
    @Test fun impossibleVerificationAndForgedCompleteDigestFail() {
        val state=MigrationCodec.fresh(inventory(),"b".repeat(64))
        reject { MigrationCodec.decode(MigrationCodec.encode(state.copy(phase=HistoryMigrationPhase.VERIFIED))) }
        val cursor=MigrationCursor(2,11,ByteArray(32))
        reject { MigrationCodec.decode(MigrationCodec.encode(state.copy(staged=listOf(cursor)+state.staged.drop(1)))) }
        reject { MigrationCodec.decode(MigrationCodec.encode(state)+byteArrayOf(0)) }
    }
}
