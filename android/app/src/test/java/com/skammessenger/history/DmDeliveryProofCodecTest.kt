package com.skammessenger.history

import org.junit.Assert.*
import org.junit.Test
import com.skammessenger.ratchet.RawStorageAck
import java.nio.ByteBuffer

/** Pure JVM structural tests. No crypto, storage, transport or delivery authority is exercised. */
class DmDeliveryProofCodecTest {
    private val safe = 9007199254740991L
    private val base = DmDeliveryProof(0, RawStorageAck(1, "A".repeat(43), "_".repeat(21) + "w", 1,
        " \r\n{\"ack\":1}\n", "A".repeat(85) + "B", "{\"list\":2} ",
        "_".repeat(86), "\n{\"cert\":3}\r\n", "-".repeat(86)))

    private fun changed(v: DmDeliveryProof = base, receivedAt: Long = v.receivedAt,
        msgId: Long = v.raw.msgId, account: String = v.raw.account, device: String = v.raw.device,
        epoch: Long = v.raw.epoch, ackText: String = v.raw.ackText, sig: String = v.raw.sig,
        listText: String = v.raw.listText, listSig: String = v.raw.listSig,
        certText: String = v.raw.certText, certSig: String = v.raw.certSig) =
        DmDeliveryProof(receivedAt, RawStorageAck(msgId, account, device, epoch,
            ackText, sig, listText, listSig, certText, certSig))

    private fun wire(v: DmDeliveryProof = base, version: Int = 1) = VaultFormat.pack {
        val r = v.raw
        int(version); long(v.receivedAt); long(r.msgId); text(r.account); text(r.device); long(r.epoch)
        text(r.ackText); text(r.sig); text(r.listText); text(r.listSig); text(r.certText); text(r.certSig)
    }
    private fun reject(code: VaultError, block: () -> Unit) {
        try { block(); fail("invalid proof shape accepted") }
        catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun bad(v: DmDeliveryProof) {
        reject(VaultError.INVALID) { DmDeliveryProofCodec.validate(v) }
        reject(VaultError.INVALID) { DmDeliveryProofCodec.encode(v) }
        reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(wire(v)) }
    }
    private fun same(expected: DmDeliveryProof, actual: DmDeliveryProof) {
        assertEquals(expected.receivedAt, actual.receivedAt)
        val a = expected.raw; val b = actual.raw
        assertEquals(a.msgId, b.msgId); assertEquals(a.account, b.account); assertEquals(a.device, b.device)
        assertEquals(a.epoch, b.epoch); assertEquals(a.ackText, b.ackText); assertEquals(a.sig, b.sig)
        assertEquals(a.listText, b.listText); assertEquals(a.listSig, b.listSig)
        assertEquals(a.certText, b.certText); assertEquals(a.certSig, b.certSig)
    }
    private fun roundTrip(v: DmDeliveryProof): ByteArray {
        DmDeliveryProofCodec.validate(v)
        val raw = DmDeliveryProofCodec.encode(v)
        assertArrayEquals(wire(v), raw); same(v, DmDeliveryProofCodec.decode(raw))
        assertArrayEquals(raw, DmDeliveryProofCodec.encode(DmDeliveryProofCodec.decode(raw)))
        return raw
    }
    private fun textFields(raw: ByteArray): List<Pair<Int, Int>> {
        val scan = ByteBuffer.wrap(raw); val fields = ArrayList<Pair<Int, Int>>()
        fun text(maximum: Int) {
            fields.add(scan.position() to maximum)
            val length = scan.int; scan.position(scan.position() + length)
        }
        assertEquals(1, scan.int); scan.long; scan.long
        text(43); text(22); scan.long
        text(4096); text(86); text(8192); text(86); text(4096); text(86)
        assertFalse(scan.hasRemaining()); return fields
    }
    private fun replaceText(raw: ByteArray, offset: Int, payload: ByteArray): ByteArray {
        val length = ByteBuffer.wrap(raw, offset, 4).int
        return raw.copyOfRange(0, offset) + VaultFormat.pack { bytes(payload) } +
            raw.copyOfRange(offset + 4 + length, raw.size)
    }

    @Test fun exactDeclarationOrderAndAllNumericBoundaryCombinationsRoundTrip() {
        assertEquals(18432, DmDeliveryProofCodec.MAX_BYTES)
        for (at in listOf(0L, safe)) for (msg in listOf(1L, safe)) for (epoch in listOf(1L, 1000000000L))
            roundTrip(changed(receivedAt = at, msgId = msg, epoch = epoch))
        val raw = roundTrip(changed(ackText = "a", listText = "b", certText = "c"))
        assertEquals(386, raw.size)
        val d = VaultFormat.Decoder(raw)
        assertEquals(1, d.int()); assertEquals(0L, d.long()); assertEquals(1L, d.long())
        assertEquals(base.raw.account, d.text(43)); assertEquals(base.raw.device, d.text(22))
        assertEquals(1L, d.long()); assertEquals("a", d.text(4096)); assertEquals(base.raw.sig, d.text(86))
        assertEquals("b", d.text(8192)); assertEquals(base.raw.listSig, d.text(86))
        assertEquals("c", d.text(4096)); assertEquals(base.raw.certSig, d.text(86)); d.end()
    }

    @Test fun maximumAsciiAndMultibyteSignedTextBoundsAreInclusive() {
        val ascii = changed(receivedAt = safe, msgId = safe, epoch = 1000000000L,
            ackText = "a".repeat(4096), listText = "l".repeat(8192), certText = "c".repeat(4096))
        assertEquals(16767, roundTrip(ascii).size)
        val unicode = changed(ackText = "é".repeat(2048), listText = "я".repeat(4096),
            certText = "\uD83D\uDE00".repeat(1024))
        assertEquals(16767, roundTrip(unicode).size)
        assertTrue(roundTrip(ascii).size < DmDeliveryProofCodec.MAX_BYTES)
    }

    @Test fun numericFailuresMapModelToInvalidAndWireToCorrupt() {
        for (n in listOf(Long.MIN_VALUE, -1L, safe + 1, Long.MAX_VALUE)) bad(changed(receivedAt = n))
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, safe + 1, Long.MAX_VALUE)) bad(changed(msgId = n))
        for (n in listOf(Long.MIN_VALUE, -1L, 0L, 1000000001L, safe, Long.MAX_VALUE)) bad(changed(epoch = n))
    }

    @Test fun accountAndDeviceRequireCanonicalLengthsAlphabetAndSuffixes() {
        for (suffix in "AEIMQUYcgkosw048") roundTrip(changed(account = "_".repeat(42) + suffix))
        for (suffix in "AQgw") roundTrip(changed(device = "-".repeat(21) + suffix))
        for (s in listOf("", "A".repeat(42), "A".repeat(44), "A".repeat(42) + "B",
            base.raw.account + "=", "+" + base.raw.account.drop(1), "/" + base.raw.account.drop(1),
            " " + base.raw.account.drop(1), "\uFEFF" + base.raw.account.drop(1),
            "é" + base.raw.account.drop(1), "A".repeat(42) + "\n")) bad(changed(account = s))
        for (s in listOf("", "A".repeat(21), "A".repeat(23), "A".repeat(21) + "B",
            base.raw.device + "=", "+" + base.raw.device.drop(1), "/" + base.raw.device.drop(1),
            " " + base.raw.device.drop(1), "\uFEFF" + base.raw.device.drop(1),
            "é" + base.raw.device.drop(1), "A".repeat(21) + "\n")) bad(changed(device = s))
    }

    @Test fun signaturesAreExactly86UrlAlphabetCharactersWithNoAuthorityOrTailCanonicality() {
        for (s in listOf("A".repeat(85) + "B", "_".repeat(86), "-".repeat(86), "Az09_-".repeat(14) + "gw"))
            roundTrip(changed(sig = s, listSig = s, certSig = s))
        for (s in listOf("", "A".repeat(85), "A".repeat(87), "A".repeat(85) + "=",
            "+" + "A".repeat(85), "/" + "A".repeat(85), " " + "A".repeat(85),
            "A".repeat(85) + "\n", "\uFEFF" + "A".repeat(85), "é" + "A".repeat(85))) {
            bad(changed(sig = s)); bad(changed(listSig = s)); bad(changed(certSig = s))
        }
    }

    @Test fun signedTextMustBeNonemptyAndWithinBothCharacterAndUtf8Bounds() {
        for (s in listOf("", "x".repeat(4097), "é".repeat(2049), "\uD83D\uDE00".repeat(1025))) {
            bad(changed(ackText = s)); bad(changed(certText = s))
        }
        for (s in listOf("", "x".repeat(8193), "я".repeat(4097), "\uD83D\uDE00".repeat(2049)))
            bad(changed(listText = s))
        for (s in listOf("x".repeat(100000), "é".repeat(100000))) {
            reject(VaultError.INVALID) { DmDeliveryProofCodec.validate(changed(listText = s)) }
            reject(VaultError.INVALID) { DmDeliveryProofCodec.encode(changed(ackText = s)) }
        }
    }

    @Test fun invalidUtf16NeverGetsLossilyEncoded() {
        for (s in listOf("\uD800", "\uDC00", "a\uD800b", "\uD800\uD800")) {
            for (v in listOf(changed(ackText = s), changed(listText = s), changed(certText = s),
                changed(account = s), changed(device = s), changed(sig = s))) {
                reject(VaultError.INVALID) { DmDeliveryProofCodec.validate(v) }
                reject(VaultError.INVALID) { DmDeliveryProofCodec.encode(v) }
            }
        }
    }

    @Test fun versionTruncationsOuterBoundsAndTailsFailWithoutMutatingInput() {
        for (version in listOf(Int.MIN_VALUE, -1, 0, 2, Int.MAX_VALUE, 0x01000000))
            reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(wire(version = version)) }
        val raw = wire(); val before = raw.copyOf()
        for (size in raw.indices) reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(raw.copyOf(size)) }
        for (tail in listOf(byteArrayOf(0), byteArrayOf(1, 2), raw))
            reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(raw + tail) }
        reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(raw.copyOf(DmDeliveryProofCodec.MAX_BYTES)) }
        reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(ByteArray(DmDeliveryProofCodec.MAX_BYTES + 1)) }
        reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + raw) }
        same(base, DmDeliveryProofCodec.decode(raw)); assertArrayEquals(before, raw)
    }

    @Test fun allTextLengthsAreCheckedBeforePayloadAllocationAndUtf8IsStrict() {
        val raw = wire(); val before = raw.copyOf()
        val malformed = listOf(byteArrayOf(0x80.toByte()), byteArrayOf(0xc2.toByte()),
            byteArrayOf(0xc0.toByte(), 0x80.toByte()), byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xf4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()))
        for ((offset, maximum) in textFields(raw)) {
            for (length in listOf(Int.MIN_VALUE, -1, 0, maximum + 1, Int.MAX_VALUE, raw.size)) {
                val changed = raw.copyOf(); ByteBuffer.wrap(changed, offset, 4).putInt(length)
                reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(changed) }
            }
            for (bytes in malformed + listOf(byteArrayOf()))
                reject(VaultError.CORRUPT) { DmDeliveryProofCodec.decode(replaceText(raw, offset, bytes)) }
        }
        assertArrayEquals(before, raw)
    }

    @Test fun exactPostEncodedStringsIncludingWhitespaceBomAndNormalizationRemainOwned() {
        val value = changed(ackText = " \r\n{\"z\":1,\"a\":\"é\"}\t\n",
            listText = "\uFEFF{\"a\":\"e\u0301\"}\u0000\r\n", certText = "not JSON\n{} {} ")
        val raw = roundTrip(value); val original = raw.copyOf()
        val decoded = DmDeliveryProofCodec.decode(raw); raw.fill(0)
        same(value, decoded); assertArrayEquals(original, DmDeliveryProofCodec.encode(decoded))
        for ((expected, actual) in listOf(value.raw.ackText to decoded.raw.ackText,
            value.raw.listText to decoded.raw.listText, value.raw.certText to decoded.raw.certText))
            assertArrayEquals(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
        val copied = decoded.copy(receivedAt = safe)
        assertEquals(0L, decoded.receivedAt); assertEquals(safe, copied.receivedAt); assertSame(decoded.raw, copied.raw)
        assertFalse(DmDeliveryProofCodec.encode(changed(value, ackText = value.raw.ackText.trim())).contentEquals(original))
    }

    @Test fun structurallyValidWireMutationsArePreservedWithoutAuthenticatingOrRecalculatingTime() {
        val original = wire(); val altered = original.copyOf()
        ByteBuffer.wrap(altered, 4, 8).putLong(safe)
        ByteBuffer.wrap(altered, 12, 8).putLong(2)
        val decoded = DmDeliveryProofCodec.decode(altered)
        same(changed(receivedAt = safe, msgId = 2), decoded)
        assertArrayEquals(altered, DmDeliveryProofCodec.encode(decoded))
        val unverified = changed(account = "-".repeat(42) + "8", device = "A".repeat(22),
            ackText = "false", listText = "[]", certText = "null", sig = "Z".repeat(86))
        same(unverified, DmDeliveryProofCodec.decode(wire(unverified)))
        assertFalse(original.contentEquals(altered))
    }
}
