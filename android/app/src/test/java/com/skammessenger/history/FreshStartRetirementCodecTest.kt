package com.skammessenger.history

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

/** Wire compatibility only; these records are not source-retirement or enrollment test doubles. */
class FreshStartRetirementCodecTest {
    private val intent="0123456789abcdef".repeat(4)
    private val namespace="fedcba9876543210".repeat(4)
    private val preparedAt=0x0102030405060708L
    private val retiredAt=0x1112131415161718L
    private fun hex(value:String)=value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    // Independent literal v2 vector followed by the sole v3 field.
    private val v2=hex("00000002000000060000000f00000040"+
        "30313233343536373839616263646566".repeat(4)+"0102030405060708"+
        "00000040"+"66656463626139383736353433323130".repeat(4))
    private val v3=hex("00000003000000060000000f00000040"+
        "30313233343536373839616263646566".repeat(4)+"0102030405060708"+
        "00000040"+"66656463626139383736353433323130".repeat(4)+"1112131415161718")

    @Test fun v3BindsTheExistingIntentNamespaceAndRetirementTimeWithoutServerDeletion() {
        val value=HistoryFreshStart(intent,preparedAt,namespace,retiredAt)
        assertArrayEquals(v3,FreshStartCodec.encode(value))
        assertEquals(value,FreshStartCodec.decode(v3))
        assertEquals("retired",value.phase)
        assertTrue(value.legacyRetirementAllowed);assertTrue(value.runtimeAllowed)
        assertFalse(value.serverDeletionEligible)
        assertFalse(value.importsLegacyMessages);assertFalse(value.importsLegacyDrafts)
        assertFalse(value.automaticallyRetriesLegacySends)
    }

    @Test fun preparedV2DoesNotAcquireRetirementFromDecodingOrReencoding() {
        val value=FreshStartCodec.decode(v2)
        assertEquals(HistoryFreshStart(intent,preparedAt,namespace),value)
        assertNull(value.retiredAt);assertEquals("prepared",value.phase)
        assertFalse(value.runtimeAllowed);assertFalse(value.legacyRetirementAllowed)
        assertArrayEquals(v2,FreshStartCodec.encode(value))
        val relabeled=v2.copyOf().also { ByteBuffer.wrap(it).putInt(0,3) }
        assertEquals(VaultError.CORRUPT,assertThrows(VaultException::class.java) {
            FreshStartCodec.decode(relabeled)
        }.code)
    }

    @Test fun retirementRequiresNamespaceAndCannotPredatePreparation() {
        for(value in listOf(HistoryFreshStart(intent,preparedAt,null,retiredAt),
            HistoryFreshStart(intent,preparedAt,namespace,preparedAt-1),
            HistoryFreshStart(intent,preparedAt,namespace,-1))) {
            assertEquals(VaultError.INVALID,assertThrows(VaultException::class.java) {
                FreshStartCodec.encode(value)
            }.code)
        }
        val beforePreparation=v3.copyOf().also { ByteBuffer.wrap(it).putLong(it.size-8,preparedAt-1) }
        assertEquals(VaultError.CORRUPT,assertThrows(VaultException::class.java) {
            FreshStartCodec.decode(beforePreparation)
        }.code)
    }

    @Test fun truncatedAndAppendedRetirementCannotBeAcceptedAsPreparedPolicy() {
        for(size in 0 until v3.size)assertEquals(VaultError.CORRUPT,
            assertThrows(VaultException::class.java) {FreshStartCodec.decode(v3.copyOf(size))}.code)
        for(raw in listOf(v3+byteArrayOf(0),v2+hex("1112131415161718"))) {
            assertEquals(VaultError.CORRUPT,assertThrows(VaultException::class.java) {
                FreshStartCodec.decode(raw)
            }.code)
        }
    }
}
