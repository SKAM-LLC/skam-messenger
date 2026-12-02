package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test

class VaultFormatTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun rfc5869Vector1Prefix() {
        val result = VaultFormat.hkdf(ByteArray(22) { 0x0b }, hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"))
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"), result)
    }
    @Test fun canonicalFieldsCannotBeRepartitioned() {
        assertFalse(VaultFormat.context("row", byteArrayOf(1), byteArrayOf(2, 3)).contentEquals(
            VaultFormat.context("row", byteArrayOf(1, 2), byteArrayOf(3))))
        assertFalse(VaultFormat.context("row", byteArrayOf(1)).contentEquals(VaultFormat.context("header", byteArrayOf(1))))
    }
    @Test fun passwordsAreNotTrimmedOrNormalized() {
        assertFalse(VaultFormat.code(" word ".toCharArray()).contentEquals(VaultFormat.code("word".toCharArray())))
        assertFalse(VaultFormat.code("é".toCharArray()).contentEquals(VaultFormat.code("e\u0301".toCharArray())))
        assertThrows(VaultException::class.java) { VaultFormat.code(charArrayOf('\uD800')) }
        assertThrows(VaultException::class.java) { VaultFormat.code(CharArray(1025) { 'x' }) }
    }
    @Test fun boundedDecodeRejectsTruncationTrailingBytesAndNegativeLengths() {
        assertThrows(VaultException::class.java) { VaultFormat.Decoder(byteArrayOf(0)).int() }
        assertThrows(VaultException::class.java) { VaultFormat.Decoder(VaultFormat.int(-1)).bytes(32) }
        assertThrows(VaultException::class.java) { VaultFormat.Decoder(VaultFormat.int(1000)).bytes(32) }
        assertThrows(VaultException::class.java) { VaultFormat.Decoder(byteArrayOf(1)).end() }
    }
    @Test fun bucketBoundsNeverWrapOrTruncate() {
        assertEquals(512, VaultFormat.bucket(512)); assertEquals(1024, VaultFormat.bucket(513))
        assertEquals(VaultFormat.MAX_RECORD, VaultFormat.bucket(VaultFormat.MAX_RECORD))
        assertThrows(VaultException::class.java) { VaultFormat.bucket(Int.MAX_VALUE) }
    }
    @Test fun scopeRejectsCredentialsAndMalformedIdentity() {
        assertThrows(VaultException::class.java) { HistoryAccount("https://user@server", "a".repeat(43)) }
        assertThrows(VaultException::class.java) { HistoryAccount("http://server", "a".repeat(43)) }
        assertThrows(VaultException::class.java) { HistoryAccount("https://server", "a") }
    }
    @Test fun textBoundsAreUtf8BytesAndRejectInvalidUtf16() {
        VaultFormat.textBound("я".repeat(128),256)
        assertThrows(VaultException::class.java) { VaultFormat.textBound("я".repeat(129),256) }
        assertThrows(VaultException::class.java) { VaultFormat.pack { text("\uD800") } }
        val raw=VaultFormat.pack { text("Тест") }
        assertEquals("Тест",VaultFormat.Decoder(raw).text(8))
    }
    @Test fun mediaBucketAndServerScopeHaveExplicitBounds() {
        assertEquals(1048576,VaultFormat.bucket(700000,VaultFormat.MAX_MEDIA))
        assertThrows(VaultException::class.java){VaultFormat.bucket(VaultFormat.MAX_MEDIA+1,VaultFormat.MAX_MEDIA)}
        assertThrows(VaultException::class.java){HistoryAccount("https://","a".repeat(43))}
        assertThrows(VaultException::class.java){HistoryAccount("https://server\n","a".repeat(43))}
    }
}
