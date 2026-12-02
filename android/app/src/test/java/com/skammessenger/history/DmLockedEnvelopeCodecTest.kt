package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.EnvelopePurpose
import com.skammessenger.ratchet.IncomingEnvelope
import java.nio.ByteBuffer

/** Pure JVM shape/ownership tests; no signature, ciphertext, storage or admission authority. */
class DmLockedEnvelopeCodecTest {
    private val safe = 9007199254740991L
    private val magic = 0x444D4931
    private val base = DmLockedEnvelope("0123456789abcdef".repeat(4), "_".repeat(21) + "w", 1,
        IncomingEnvelope(1, "{}", "-".repeat(85) + "Q", 0, null))

    private fun changed(v: DmLockedEnvelope = base, msgId: Long = v.incoming.msgId,
        ts: Long = v.incoming.ts, sig: String = v.incoming.sig,
        text: String = v.incoming.envelopeText, purpose: EnvelopePurpose? = v.incoming.purpose) =
        v.copy(incoming = IncomingEnvelope(msgId, text, sig, ts, purpose))

    private fun wire(v: DmLockedEnvelope = base, header: Int = magic,
        payload: ByteArray = VaultFormat.utf8(v.incoming.envelopeText)) = VaultFormat.pack {
        int(header); text(v.namespace); text(v.device); long(v.epoch)
        long(v.incoming.msgId); long(v.incoming.ts); text(v.incoming.sig); bytes(payload)
    }
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid locked envelope shape accepted") }
        catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun bad(v: DmLockedEnvelope) {
        reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(wire(v)) }
    }
    private fun same(expected: DmLockedEnvelope, actual: DmLockedEnvelope) {
        assertEquals(expected.namespace, actual.namespace); assertEquals(expected.device, actual.device)
        assertEquals(expected.epoch, actual.epoch)
        val a = expected.incoming; val b = actual.incoming
        assertEquals(a.msgId, b.msgId); assertEquals(a.ts, b.ts); assertEquals(a.sig, b.sig)
        assertEquals(a.envelopeText, b.envelopeText); assertNull(b.purpose)
    }
    private fun roundTrip(v: DmLockedEnvelope): ByteArray {
        val raw = DmLockedEnvelopeCodec.encode(v)
        assertEquals(216 + VaultFormat.utf8(v.incoming.envelopeText).size, raw.size)
        assertArrayEquals(wire(v), raw); same(v, DmLockedEnvelopeCodec.decode(raw))
        assertArrayEquals(raw, DmLockedEnvelopeCodec.encode(DmLockedEnvelopeCodec.decode(raw)))
        return raw
    }
    private fun replaceField(raw: ByteArray, offset: Int, payload: ByteArray): ByteArray {
        val n = ByteBuffer.wrap(raw, offset, 4).int
        return raw.copyOfRange(0, offset) + VaultFormat.pack { bytes(payload) } +
            raw.copyOfRange(offset + 4 + n, raw.size)
    }

    @Test fun exactMagicOrderAndAllScopeFieldsRoundTripAtSafeNumericBoundaries() {
        assertEquals(131072, DmLockedEnvelopeCodec.MAX_BYTES)
        assertEquals(216, DmLockedEnvelopeCodec.HEADER_BYTES)
        assertEquals(130856, DmLockedEnvelopeCodec.MAX_ENVELOPE_BYTES)
        assertEquals(216, roundTrip(changed(text = "")).size) // Opaque UTF-8 has no minimum in this codec.
        val v = changed(base.copy(namespace = "f".repeat(64), device = "A".repeat(21) + "g", epoch = safe),
            msgId = safe, ts = safe, text = "not JSON", sig = "_".repeat(85) + "w")
        val d = VaultFormat.Decoder(roundTrip(v))
        assertEquals(magic, d.int()); assertEquals(v.namespace, d.text(64)); assertEquals(v.device, d.text(22))
        assertEquals(safe, d.long()); assertEquals(safe, d.long()); assertEquals(safe, d.long())
        assertEquals(v.incoming.sig, d.text(86)); assertArrayEquals("not JSON".toByteArray(), d.bytes(130856)); d.end()
        roundTrip(base.copy(epoch = 1000000001L)) // Epoch is SAFE-bounded, not the certificate codec's 1e9.
    }

    @Test fun fullPacketLimitCountsUtf8BytesForAsciiTwoThreeAndFourByteCharacters() {
        val maximum = DmLockedEnvelopeCodec.MAX_ENVELOPE_BYTES
        for (text in listOf("x".repeat(maximum), "é".repeat(maximum / 2),
            "\u20AC".repeat(maximum / 3) + "xx", "\uD83D\uDE00".repeat(maximum / 4))) {
            assertEquals(maximum, VaultFormat.utf8(text).size)
            assertEquals(131072, roundTrip(changed(text = text)).size)
        }
        for (text in listOf("x".repeat(maximum + 1), "é".repeat(maximum / 2 + 1),
            "\u20AC".repeat(maximum / 3 + 1), "\uD83D\uDE00".repeat(maximum / 4 + 1)))
            bad(changed(text = text))
        reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(changed(text = "x".repeat(200000))) }
    }

    @Test fun invalidUtf16AndMalformedUtf8NeverReceiveReplacementCharacters() {
        for (text in listOf("\uD800", "\uDC00", "x\uD800y", "\uD800\uD800")) {
            reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(changed(text = text)) }
            reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(base.copy(namespace = text)) }
            reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(base.copy(device = text)) }
            reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(changed(sig = text)) }
        }
        val raw = wire(changed(text = "x".repeat(100))) // Keep malformed header tests above the outer minimum.
        val malformed = listOf(byteArrayOf(0x80.toByte()), byteArrayOf(0xc2.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            byteArrayOf(0xe2.toByte(), 0x82.toByte()))
        for (offset in listOf(4, 72, 122, 212)) for (payload in malformed)
            reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(replaceField(raw, offset, payload)) }
    }

    @Test fun numericBoundsRejectNegativeZeroWhereForbiddenAndUnsafeIntegers() {
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, safe + 1, Long.MAX_VALUE)) {
            bad(base.copy(epoch = n)); bad(changed(msgId = n))
        }
        for (n in listOf(Long.MIN_VALUE, -1L, safe + 1, Long.MAX_VALUE)) bad(changed(ts = n))
        for (n in listOf(1L, safe)) roundTrip(changed(base.copy(epoch = n), msgId = n, ts = n))
        roundTrip(changed(ts = 0))
    }

    @Test fun namespaceDeviceAndSignatureRequireExactCanonicalLengthsAlphabetsAndSuffixes() {
        for (suffix in "AQgw") roundTrip(changed(base.copy(device = "_".repeat(21) + suffix),
            sig = "_".repeat(85) + suffix))
        for (namespace in listOf("", "a".repeat(63), "a".repeat(65), "A".repeat(64),
            "g".repeat(64), "0".repeat(63) + "\n", "\uFEFF" + "0".repeat(63)))
            bad(base.copy(namespace = namespace))
        for (n in listOf(22, 86)) {
            for (s in listOf("", "A".repeat(n - 1), "A".repeat(n + 1), "A".repeat(n - 1) + "B",
                "A".repeat(n - 1) + "_", "A".repeat(n) + "=", "+" + "A".repeat(n - 1),
                "/" + "A".repeat(n - 1), " " + "A".repeat(n - 1), "é" + "A".repeat(n - 1),
                "\uFEFF" + "A".repeat(n - 1), "A".repeat(n - 1) + "\n", "\u0000" + "A".repeat(n - 1))) {
                if (n == 22) bad(base.copy(device = s)) else bad(changed(sig = s))
            }
        }
    }

    @Test fun purposeIsAlwaysAbsentAndCannotBeEncodedOrSmuggledAsTrailingMetadata() {
        for (purpose in listOf(EnvelopePurpose("group-control", 1, 1), EnvelopePurpose("", 0, -1)))
            reject(VaultError.INVALID) { DmLockedEnvelopeCodec.encode(changed(purpose = purpose)) }
        val raw = wire()
        assertNull(DmLockedEnvelopeCodec.decode(raw).incoming.purpose)
        reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(raw + VaultFormat.pack { int(1); text("purpose") }) }
    }

    @Test fun unknownMagicEverySmallPacketTruncationTailsAndOuterBoundsFailWithoutInputChanges() {
        for (header in listOf(Int.MIN_VALUE, -1, 0, 1, 0x444D4930, 0x444D4932, 0x31494D44, Int.MAX_VALUE))
            reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(wire(header = header)) }
        val raw = wire(); val before = raw.copyOf()
        for (size in raw.indices) reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(raw.copyOf(size)) }
        for (tail in listOf(byteArrayOf(0), byteArrayOf(1, 2), raw))
            reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(raw + tail) }
        reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + raw) }
        reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(ByteArray(131073)) }
        val full = wire(changed(text = "x".repeat(130856)))
        for (size in listOf(215, 216, 217, full.size - 1))
            reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(full.copyOf(size)) }
        same(base, DmLockedEnvelopeCodec.decode(raw)); assertArrayEquals(before, raw)
    }

    @Test fun everyLengthPrefixIsCheckedBeforeAllocationAndExactlyMatchesRemainingPayload() {
        val raw = wire(); val before = raw.copyOf()
        for ((offset, maximum) in listOf(4 to 64, 72 to 22, 122 to 86, 212 to 130856)) {
            for (n in listOf(Int.MIN_VALUE, -1, maximum + 1, Int.MAX_VALUE, raw.size)) {
                val altered = raw.copyOf(); ByteBuffer.wrap(altered, offset, 4).putInt(n)
                reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(altered) }
            }
            val altered = raw.copyOf(); ByteBuffer.wrap(altered, offset, 4).putInt(0)
            reject(VaultError.CORRUPT) { DmLockedEnvelopeCodec.decode(altered) } // Nonempty original becomes tail/invalid shape.
        }
        assertArrayEquals(before, raw)
    }

    @Test fun opaqueBytesBomWhitespaceNormalizationAndBufferOwnershipRemainExactWithoutAuthority() {
        val text = " \r\n\uFEFF{\"z\":1,\"a\":\"e\u0301\"}\t\u0000\n"
        val v = changed(text = text); val raw = roundTrip(v); val before = raw.copyOf()
        val decoded = DmLockedEnvelopeCodec.decode(raw); raw.fill(0)
        same(v, decoded); assertArrayEquals(before, DmLockedEnvelopeCodec.encode(decoded))
        assertArrayEquals(VaultFormat.utf8(text), VaultFormat.utf8(decoded.incoming.envelopeText))
        val first = DmLockedEnvelopeCodec.encode(decoded); val second = DmLockedEnvelopeCodec.encode(decoded)
        assertNotSame(first, second); first.fill(0); assertArrayEquals(before, second)
        val altered = before.copyOf(); ByteBuffer.wrap(altered, 98, 8).putLong(safe)
        same(v.copy(epoch = safe), DmLockedEnvelopeCodec.decode(altered))
        assertArrayEquals(altered, DmLockedEnvelopeCodec.encode(DmLockedEnvelopeCodec.decode(altered)))
        assertFalse(before.contentEquals(DmLockedEnvelopeCodec.encode(changed(v, text = text.trim()))))
    }
}
