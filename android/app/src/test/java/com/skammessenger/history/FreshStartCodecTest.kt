package com.skammessenger.history

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class FreshStartCodecTest {
    private val intent="0123456789abcdef".repeat(4)
    private val namespaceId="fedcba9876543210".repeat(4)
    private val createdAt=0x0102030405060708L

    private fun hex(value:String)=value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Literal protocol vectors, independent of production serialization and its constants.
    private val goldenV1=hex(
        "00000001000000060000000f00000040"+
        "30313233343536373839616263646566".repeat(4)+"0102030405060708")
    private val goldenV2=hex(
        "00000002000000060000000f00000040"+
        "30313233343536373839616263646566".repeat(4)+"0102030405060708"+
        "00000040"+"66656463626139383736353433323130".repeat(4))

    // Independent fixture builder only for malformed fields and boundary cases.
    private fun wire(version:Int=2,intent:String=this.intent,id:String?=namespaceId,
        time:Long=createdAt):ByteArray {
        val intentBytes=intent.toByteArray(Charsets.UTF_8)
        val idBytes=id?.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(24+intentBytes.size+(idBytes?.let { 4+it.size } ?: 0))
            .order(ByteOrder.BIG_ENDIAN).apply {
                putInt(version);putInt(6);putInt(15)
                putInt(intentBytes.size);put(intentBytes);putLong(time)
                if(idBytes!=null) { putInt(idBytes.size);put(idBytes) }
            }.array()
    }
    private fun reject(raw:ByteArray,label:String) {
        val error=assertThrows(label,VaultException::class.java) { FreshStartCodec.decode(raw) }
        assertEquals(label,VaultError.CORRUPT,error.code)
    }
    private fun reject(value:HistoryFreshStart,label:String) {
        val error=assertThrows(label,VaultException::class.java) { FreshStartCodec.encode(value) }
        assertEquals(label,VaultError.INVALID,error.code)
    }
    private fun assertPrepared(value:HistoryFreshStart) {
        assertEquals("prepared",value.phase)
        assertFalse(value.importsLegacyMessages);assertFalse(value.importsLegacyDrafts)
        assertFalse(value.automaticallyRetriesLegacySends);assertFalse(value.legacyRetirementAllowed)
        assertFalse(value.serverDeletionEligible);assertFalse(value.runtimeAllowed)
    }

    @Test fun v2ExactBytesRequireNamespaceAfterTimestampAndPreservePreparedPolicy() {
        val value=HistoryFreshStart(intent,createdAt,namespaceId)
        assertEquals(156,goldenV2.size)
        assertArrayEquals(goldenV2,FreshStartCodec.encode(value))
        val decoded=FreshStartCodec.decode(goldenV2)
        assertEquals(value,decoded);assertEquals(namespaceId,decoded.namespaceId)
        assertPrepared(decoded)
    }

    @Test fun v1RemainsReadableAndByteCompatibleWithoutInventingANamespace() {
        val legacy=HistoryFreshStart(intent,createdAt)
        assertEquals(88,goldenV1.size)
        val decoded=FreshStartCodec.decode(goldenV1)
        assertEquals(legacy,decoded);assertNull(decoded.namespaceId);assertPrepared(decoded)
        assertArrayEquals(goldenV1,FreshStartCodec.encode(legacy))
        assertArrayEquals(goldenV1,FreshStartCodec.encode(decoded))
    }

    @Test fun v2RoundTripsDistinctIdsAndFullNonnegativeTimestampRange() {
        for(time in listOf(0L,createdAt,Long.MAX_VALUE)) {
            for((first,second) in listOf(intent to namespaceId,"0".repeat(64) to "f".repeat(64))) {
                val value=HistoryFreshStart(first,time,second)
                val encoded=FreshStartCodec.encode(value)
                assertArrayEquals(wire(intent=first,id=second,time=time),encoded)
                assertEquals(value,FreshStartCodec.decode(encoded))
                assertPrepared(FreshStartCodec.decode(encoded))
            }
            val legacy=HistoryFreshStart(intent,time)
            assertEquals(legacy,FreshStartCodec.decode(wire(version=1,id=null,time=time)))
            assertArrayEquals(wire(version=1,id=null,time=time),FreshStartCodec.encode(legacy))
        }
    }

    @Test fun everyTruncationAndTrailingDataAreCorruptInBothVersions() {
        for(raw in listOf(goldenV1,goldenV2)) {
            for(size in 0 until raw.size)reject(raw.copyOf(size),"${raw.size}-byte record truncated at $size")
            for(tail in listOf(byteArrayOf(0),byteArrayOf(-1),ByteArray(8),goldenV1,goldenV2))
                reject(raw+tail,"${raw.size}-byte record with ${tail.size} trailing bytes")
        }
    }

    @Test fun v2CannotOmitNamespaceAndVersionChangesCannotHideOrInventIt() {
        reject(wire(id=null),"v2 missing namespace length and value")
        reject(wire(id=""),"v2 empty namespace")
        reject(goldenV1.copyOf().also { ByteBuffer.wrap(it).putInt(0,2) },"v1 relabeled as v2")
        reject(goldenV2.copyOf().also { ByteBuffer.wrap(it).putInt(0,1) },"v2 relabeled as v1")
    }

    @Test fun unknownVersionsSubtypesAndEveryDifferentPolicyByteAreCorrupt() {
        for(raw in listOf(goldenV1,goldenV2)) {
            for(version in listOf(Int.MIN_VALUE,-1,0,3,Int.MAX_VALUE))
                reject(raw.copyOf().also { ByteBuffer.wrap(it).putInt(0,version) },"version $version")
            for(subtype in listOf(Int.MIN_VALUE,-1,0,5,7,Int.MAX_VALUE))
                reject(raw.copyOf().also { ByteBuffer.wrap(it).putInt(4,subtype) },"subtype $subtype")
            for(policy in (0..255).filter { it!=15 }+listOf(Int.MIN_VALUE,-1,256,Int.MAX_VALUE))
                reject(raw.copyOf().also { ByteBuffer.wrap(it).putInt(8,policy) },"policy $policy")
        }
    }

    @Test fun bothIdsRequireExactly64LowercaseHexCharactersInBothDirections() {
        val invalid=listOf("","a".repeat(63),"a".repeat(65),"A"+intent.drop(1),
            "g"+intent.drop(1)," "+intent.drop(1),"\u0000"+intent.drop(1),
            "é"+intent.drop(1),intent.dropLast(1)+"\n",intent.dropLast(1)+"Ｇ")
        for((index,bad) in invalid.withIndex()) {
            reject(wire(intent=bad),"v2 intent case $index")
            reject(wire(id=bad),"v2 namespace case $index")
            reject(wire(version=1,intent=bad,id=null),"v1 intent case $index")
            reject(HistoryFreshStart(bad,createdAt,namespaceId),"encode v2 intent case $index")
            reject(HistoryFreshStart(intent,createdAt,bad),"encode v2 namespace case $index")
            reject(HistoryFreshStart(bad,createdAt),"encode v1 intent case $index")
        }
    }

    @Test fun invalidLengthPrefixesAndMalformedUtf8CannotShiftFieldBoundaries() {
        for(raw in listOf(goldenV1,goldenV2)) {
            val offsets=if(raw.size==88)listOf(12)else listOf(12,88)
            for(offset in offsets) {
                for(length in listOf(Int.MIN_VALUE,-1,0,63,65,Int.MAX_VALUE))
                    reject(raw.copyOf().also { ByteBuffer.wrap(it).putInt(offset,length) },"length $length at $offset")
                reject(raw.copyOf().also { it[offset+4]=0x80.toByte() },"invalid UTF-8 continuation at $offset")
                reject(raw.copyOf().also { it[offset+4]=0xc0.toByte();it[offset+5]=0xaf.toByte() },"overlong UTF-8 at $offset")
            }
        }
    }

    @Test fun negativeTimestampsAreRejectedForBothVersionsInBothDirections() {
        for(time in listOf(-1L,Long.MIN_VALUE)) {
            reject(wire(time=time),"v2 timestamp $time")
            reject(wire(version=1,id=null,time=time),"v1 timestamp $time")
            reject(HistoryFreshStart(intent,time,namespaceId),"encode v2 timestamp $time")
            reject(HistoryFreshStart(intent,time),"encode v1 timestamp $time")
        }
    }
}
