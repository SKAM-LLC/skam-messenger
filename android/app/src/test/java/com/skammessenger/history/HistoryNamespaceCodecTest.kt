package com.skammessenger.history

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class HistoryNamespaceCodecTest {
    private val intent="0123456789abcdef".repeat(4)
    private val namespaceId="fedcba9876543210".repeat(4)
    private val createdAt=0x0102030405060708L

    // Independent wire fixture: no production encoder or VaultFormat helpers.
    private fun wire(intent:String=this.intent,id:String=namespaceId,time:Long=createdAt):ByteArray {
        val intentBytes=intent.toByteArray(Charsets.UTF_8)
        val idBytes=id.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(24+intentBytes.size+idBytes.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(1).putInt(7).putInt(intentBytes.size).put(intentBytes)
            .putInt(idBytes.size).put(idBytes).putLong(time).array()
    }
    private fun reject(raw:ByteArray,label:String) {
        val error=assertThrows(label,VaultException::class.java) { HistoryNamespaceCodec.decode(raw) }
        assertEquals(label,VaultError.CORRUPT,error.code)
    }
    private fun reject(value:HistoryNamespaceAnchor,label:String) {
        val error=assertThrows(label,VaultException::class.java) { HistoryNamespaceCodec.encode(value) }
        assertEquals(label,VaultError.INVALID,error.code)
    }

    @Test fun exactBigEndianWireLayoutAndFieldOrder() {
        val value=HistoryNamespaceAnchor(intent,namespaceId,createdAt,0)
        // Literal vector also pins the independent fixture builder's field ordering.
        val expected=("000000010000000700000040"+
            "30313233343536373839616263646566".repeat(4)+"00000040"+
            "66656463626139383736353433323130".repeat(4)+"0102030405060708")
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected,wire())
        assertEquals(152,expected.size)
        assertArrayEquals(expected,HistoryNamespaceCodec.encode(value))
        assertEquals(value,HistoryNamespaceCodec.decode(expected))
        assertEquals(value,HistoryNamespaceCodec.decode(HistoryNamespaceCodec.encode(value)))
        assertArrayEquals(expected,HistoryNamespaceCodec.encode(HistoryNamespaceCodec.decode(expected)))
    }

    @Test fun directoryVersionIsExplicitAndOldNamespacesNeverAcquireItByDecoding() {
        val old=wire()
        assertEquals(0,HistoryNamespaceCodec.decode(old).directoryVersion)
        val modern=old.copyOf().also { ByteBuffer.wrap(it).putInt(0,2) }
        val value=HistoryNamespaceAnchor(intent,namespaceId,createdAt)
        assertEquals(1,value.directoryVersion)
        assertArrayEquals(modern,HistoryNamespaceCodec.encode(value))
        assertEquals(value,HistoryNamespaceCodec.decode(modern))
        for(raw in listOf(old,modern)) {
            for(size in 0 until raw.size)reject(raw.copyOf(size),"versioned truncation $size")
            reject(raw+byteArrayOf(0),"versioned trailing byte")
        }
        reject(value.copy(directoryVersion=2),"unknown directory capability")
    }
    @Test fun nonnegativeTimestampBoundariesAreAcceptedWithoutNarrowing() {
        for(time in listOf(0L,Long.MAX_VALUE)) {
            val value=HistoryNamespaceAnchor(intent,namespaceId,time,0)
            assertEquals(value,HistoryNamespaceCodec.decode(wire(time=time)))
            assertArrayEquals(wire(time=time),HistoryNamespaceCodec.encode(value))
        }
    }

    @Test fun everyTruncationAndTrailingDataAreCorrupt() {
        val raw=wire()
        for(size in 0 until raw.size)reject(raw.copyOf(size),"truncated at $size")
        for(tail in listOf(byteArrayOf(0),byteArrayOf(-1),ByteArray(8),raw))
            reject(raw+tail,"trailing ${tail.size} bytes")
    }

    @Test fun unknownVersionsAndSubtypesAreCorrupt() {
        for(version in listOf(Int.MIN_VALUE,-1,0,3,Int.MAX_VALUE))
            reject(wire().also { ByteBuffer.wrap(it).putInt(0,version) },"version $version")
        for(subtype in listOf(Int.MIN_VALUE,-1,0,6,8,Int.MAX_VALUE))
            reject(wire().also { ByteBuffer.wrap(it).putInt(4,subtype) },"subtype $subtype")
    }

    @Test fun bothIdsRequireExactly64LowercaseHexCharacters() {
        val invalid=listOf("","a".repeat(63),"a".repeat(65),"A"+intent.drop(1),
            "g"+intent.drop(1)," "+intent.drop(1),"\u0000"+intent.drop(1),"é"+intent.drop(1))
        for(bad in invalid) {
            val label="invalid ID ${bad.toByteArray(Charsets.UTF_8).size} bytes"
            reject(wire(intent=bad),"intent: $label")
            reject(wire(id=bad),"namespace: $label")
            reject(HistoryNamespaceAnchor(bad,namespaceId,createdAt),"intent: $label")
            reject(HistoryNamespaceAnchor(intent,bad,createdAt),"namespace: $label")
        }
        // Valid text lengths must not hide malformed UTF-8 or overflowed length prefixes.
        for(offset in listOf(8,76)) {
            for(length in listOf(Int.MIN_VALUE,-1,0,63,65,Int.MAX_VALUE))
                reject(wire().also { ByteBuffer.wrap(it).putInt(offset,length) },"length $length at $offset")
            reject(wire().also { it[offset+4]=0x80.toByte() },"malformed UTF-8 at ${offset+4}")
        }
    }

    @Test fun negativeTimestampsAreRejectedInBothDirections() {
        for(time in listOf(-1L,Long.MIN_VALUE)) {
            reject(wire(time=time),"timestamp $time")
            reject(HistoryNamespaceAnchor(intent,namespaceId,time,0),"timestamp $time")
        }
    }
}
