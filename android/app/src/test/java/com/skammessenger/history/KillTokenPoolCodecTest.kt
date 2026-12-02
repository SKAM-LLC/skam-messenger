package com.skammessenger.history

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class KillTokenPoolCodecTest {
    private val scope = HistoryAccount("https://a", "A".repeat(43))
    private val life = "A".repeat(22)
    private fun context(slot: Int = 2) = KillPoolContext(ByteArray(32) { it.toByte() },
        ByteArray(64) { (32 + it).toByte() }, slot, ByteArray(32) { (96 + it).toByte() })
    private fun filler(n: Int) = ByteArray(n) { 0x55 }
    private fun candidate(rev: Long = 1, identity: HistoryAccount = scope, lifecycle: String = life,
        request: Byte = 1, token: Byte = 2) = KillPoolCandidate.fromJournal(identity, lifecycle, rev,
        KillTokenWire.id(ByteArray(16) { request }), ByteArray(32) { token })
    private fun plain(c: KillPoolCandidate?, cell: Int = 0) = KillTokenPoolCodec.encode(context(), cell, c, ::filler)
    private fun reject(code: VaultError? = null, block: () -> Unit) {
        try { block(); fail("invalid pool input accepted") }
        catch (e: VaultException) { if (code != null) assertEquals(code, e.code) }
    }
    private fun length(raw: ByteArray) = ByteBuffer.wrap(raw).short.toInt() and 65535

    @Test fun binaryLayoutMatchesIndependentFixedVectorAndPaddingIsFixed() {
        val token = ByteArray(32) { it.toByte() }
        KillPoolCandidate.fromJournal(scope, life, 0x01020304, KillTokenWire.id(ByteArray(16) { it.toByte() }), token).use {
            val encoded = plain(it, 1)
            assertEquals(464, encoded.size)
            assertEquals("009101011b1ae95254719bd0f342e1029686084b51da7f8dc317f7149e52af60af122ede000968747470733a2f2f6100000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000001020304000102030405060708090a0b0c0d0e0f000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", VaultFormat.hex(encoded.copyOfRange(0, length(encoded) + 2)))
            assertTrue(encoded.drop(length(encoded) + 2).all { b -> b == 0x55.toByte() })
        }
        for (origin in listOf("https://a", "https://" + "a".repeat(248))) {
            candidate(identity = scope.copy(server = origin)).use {
                val encoded = plain(it)
                assertEquals(136 + origin.length, length(encoded))
                assertEquals(464 - 2 - length(encoded), encoded.drop(2 + length(encoded)).size)
                assertTrue(encoded.drop(2 + length(encoded)).size >= 70)
                KillTokenPoolCodec.decode(context(), 0, encoded)!!.use { decoded -> assertEquals(1L, decoded.revision) }
            }
        }
        val dummy = plain(null)
        assertEquals(34, length(dummy)); assertNull(KillTokenPoolCodec.decode(context(), 0, dummy))
    }

    @Test fun onlyFourCoherentPairShapesRoundTrip() {
        val pairs = listOf(KillPoolPair.take(null, null), KillPoolPair.take(null, candidate()),
            KillPoolPair.take(candidate(), null), KillPoolPair.take(candidate(), candidate(2, request = 3, token = 4)))
        pairs.forEach { pair -> pair.use {
            val a = KillTokenPoolCodec.decode(context(), 0, plain(it.candidate(0), 0))
            val p = KillTokenPoolCodec.decode(context(), 1, plain(it.candidate(1), 1))
            KillPoolPair.take(a, p).use { restored ->
                assertEquals(it.candidate(0)?.revision, restored.candidate(0)?.revision)
                assertEquals(it.candidate(1)?.revision, restored.candidate(1)?.revision)
            }
        } }
    }

    @Test fun bindingPinsEveryManifestFieldAndCopiesInputs() {
        val i = ByteArray(32); val d = ByteArray(64); val g = ByteArray(32)
        val ctx = KillPoolContext(i, d, 0, g)
        val plain = KillTokenPoolCodec.encode(ctx, 0, null, ::filler)
        val before = ctx.binding(0)
        i.fill(1); d.fill(2); g.fill(3)
        assertArrayEquals(before, ctx.binding(0)); assertNull(KillTokenPoolCodec.decode(ctx, 0, plain))
        val contexts = listOf(KillPoolContext(i, ByteArray(64), 0, ByteArray(32)),
            KillPoolContext(ByteArray(32), d, 0, ByteArray(32)),
            KillPoolContext(ByteArray(32), ByteArray(64), 1, ByteArray(32)),
            KillPoolContext(ByteArray(32), ByteArray(64), 0, g))
        contexts.forEach { reject(VaultError.WRONG_SCOPE) { KillTokenPoolCodec.decode(it, 0, plain) } }
        reject(VaultError.WRONG_SCOPE) { KillTokenPoolCodec.decode(ctx, 1, plain) }
        ctx.publicKey().fill(42); assertArrayEquals(ByteArray(32), ctx.publicKey())
        reject(VaultError.INVALID) { KillPoolContext(ByteArray(31), d, 0, g) }
        reject(VaultError.INVALID) { KillPoolContext(i, ByteArray(65), 0, g) }
        reject(VaultError.INVALID) { KillPoolContext(i, d, 4, g) }
        reject(VaultError.INVALID) { ctx.binding(-1) }
    }

    @Test fun everyTruncationAndOversizeIsRejectedBeforePayloadParsing() {
        candidate().use { c ->
            val raw = plain(c)
            for (n in 0 until raw.size) reject { KillTokenPoolCodec.decode(context(), 0, raw.copyOf(n)) }
            reject { KillTokenPoolCodec.decode(context(), 0, raw + byteArrayOf(1)) }
        }
        val shortRandom = ByteArray(463) { 99 }
        reject(VaultError.INVALID) { KillTokenPoolCodec.encode(context(), 0, null) { shortRandom } }
        assertTrue(shortRandom.all { it == 0.toByte() })
    }

    @Test fun malformedLengthVersionKindAndTrailingPayloadAreRejected() {
        val dummy = plain(null)
        for (n in listOf(0, 33, 35, 392, 393, 65535)) {
            val raw = dummy.copyOf(); ByteBuffer.wrap(raw).putShort(n.toShort())
            reject { KillTokenPoolCodec.decode(context(), 0, raw) }
        }
        for ((offset, value) in listOf(2 to 0, 2 to 3, 3 to 2, 3 to 255)) {
            val raw = dummy.copyOf(); raw[offset] = value.toByte()
            reject { KillTokenPoolCodec.decode(context(), 0, raw) }
        }
        candidate().use { c ->
            val original = plain(c)
            for (n in listOf(length(original) - 1, length(original) + 1)) {
                val raw = original.copyOf(); ByteBuffer.wrap(raw).putShort(n.toShort())
                reject { KillTokenPoolCodec.decode(context(), 0, raw) }
            }
        }
    }

    /** Layout byte 2 marks a hidden account; it decodes like 1 and only erases tells them apart. */
    @Test fun hiddenMarkIsTheLayoutByte() {
        val kept = KillTokenPoolCodec.encode(context(), 0, null, { ByteArray(it) { 0x55 } })
        val hidden = KillTokenPoolCodec.encode(context(), 0, null, true) { ByteArray(it) { 0x55 } }
        assertTrue(kept[2] == 1.toByte() && hidden[2] == 2.toByte())
        assertTrue(!KillTokenPoolCodec.erases(kept) && KillTokenPoolCodec.erases(hidden))
        assertTrue(KillTokenPoolCodec.decode(context(), 0, kept) == null && KillTokenPoolCodec.decode(context(), 0, hidden) == null)
        candidate().use { c ->
            val raw = KillTokenPoolCodec.encode(context(), 0, c, true) { ByteArray(it) { 0x55 } }
            assertTrue(KillTokenPoolCodec.erases(raw)); KillTokenPoolCodec.decode(context(), 0, raw)!!.close()
        }
    }

    @Test fun originAndUnsignedRevisionMustBeValidWithoutNormalization() {
        candidate().use { c ->
            val original = plain(c)
            // Candidate starts at byte 36: u16 server length, then exact ASCII origin.
            for ((offset, value) in listOf(38 to 0xff, 38 to 'H'.code, 46 to '/'.code)) {
                val raw = original.copyOf(); raw[offset] = value.toByte()
                reject(VaultError.CORRUPT) { KillTokenPoolCodec.decode(context(), 0, raw) }
            }
            for (n in listOf(0, 8, 256, 65535)) {
                val raw = original.copyOf(); ByteBuffer.wrap(raw).putShort(36, n.toShort())
                reject { KillTokenPoolCodec.decode(context(), 0, raw) }
            }
            for (revision in listOf(0, 1_000_000_001, -1)) {
                val raw = original.copyOf(); ByteBuffer.wrap(raw).putInt(36 + 2 + 9 + 32 + 16, revision)
                reject(VaultError.CORRUPT) { KillTokenPoolCodec.decode(context(), 0, raw) }
            }
        }
        candidate(1_000_000_000L).use { c -> KillTokenPoolCodec.decode(context(), 0, plain(c))!!.use {
            assertEquals(1_000_000_000L, it.revision)
        } }
    }

    @Test fun conflictingCandidatesCannotBeReducedToOneSuccessfulHalf() {
        val wrong = listOf<() -> KillPoolCandidate>(
            { candidate(3, request = 3, token = 4) },
            { candidate(2, request = 1, token = 4) },
            { candidate(2, request = 3, token = 2) },
            { candidate(2, identity = scope.copy(server = "https://b"), request = 3, token = 4) },
            { candidate(2, identity = scope.copy(account = "A".repeat(42) + "E"), request = 3, token = 4) },
            { candidate(2, lifecycle = KillTokenWire.id(ByteArray(16) { 4 }), request = 3, token = 4) })
        wrong.forEach { make ->
            val a = candidate(); val p = make()
            reject(VaultError.CONFLICT) { KillPoolPair.take(a, p) }
            reject(VaultError.STALE) { plain(a) }; reject(VaultError.STALE) { plain(p) }
        }
        reject(VaultError.CONFLICT) { KillPoolPair.take(null, candidate(2)) }
        reject(VaultError.CONFLICT) { KillPoolPair.take(candidate(), candidate()) }
    }

    @Test fun owningBuffersAreWipedAndBorrowedBuffersAreNot() {
        val token = ByteArray(32) { 73 }
        val c = KillPoolCandidate.fromJournal(scope, life, 1, life, token)
        token.fill(0)
        val raw = plain(c)
        assertTrue(raw.copyOfRange(2 + length(raw) - 32, 2 + length(raw)).all { it == 73.toByte() })
        val decoded = KillTokenPoolCodec.decode(context(), 0, raw)!!
        raw.fill(0); c.close()
        val stable = plain(decoded)
        assertTrue(stable.copyOfRange(2 + length(stable) - 32, 2 + length(stable)).all { it == 73.toByte() })
        val owned = stable.copyOfRange(36, length(stable) + 2)
        KillPoolCandidate.take(owned).close()
        assertTrue(owned.all { it == 0.toByte() })
        val bad = ByteArray(111) { 77 }
        reject { KillPoolCandidate.take(bad) }; assertTrue(bad.all { it == 0.toByte() })
        val pair = KillPoolPair.take(decoded, null); pair.close(); pair.close()
        reject(VaultError.STALE) { pair.candidate(0) }
        reject(VaultError.STALE) { plain(decoded) }
    }

    @Test fun journalSnapshotsPreserveExactRetryAndDisplacementHidesBothCandidates() {
        val empty = KillTokenServerState(scope, life, 0, null, null)
        var counter = 0
        val rng: (Int) -> ByteArray = { n -> ByteArray(n) { (++counter).toByte() } }
        fun accepted(bytes: ByteArray): KillTokenServerState {
            val s = String(bytes, Charsets.UTF_8)
            fun field(name: String) = Regex("\"$name\":\"([^\"]+)\"").find(s)!!.groupValues[1]
            val rev = Regex("\"next\":([0-9]+)").find(s)!!.groupValues[1].toLong()
            return KillTokenServerState(scope, life, rev, field("hash"), field("requestId"))
        }
        val state = KillTokenRotation.fresh(empty)
        state.use {
            it.poolPair().use { p -> assertNull(p.candidate(0)); assertNull(p.candidate(1)) }
            val request = it.prepare(empty, rng).registrationBytes()!!
            it.poolPair().use { p -> assertNull(p.candidate(0)); assertEquals(1L, p.candidate(1)!!.revision) }
            assertArrayEquals(request, it.prepare(empty) { error("third candidate") }.registrationBytes())
            val remote = accepted(request); it.observe(remote)
            it.poolPair().use { p -> assertEquals(1L, p.candidate(0)!!.revision); assertNull(p.candidate(1)) }
            val next = it.prepare(remote, rng).registrationBytes()!!
            it.poolPair().use { p -> assertEquals(1L, p.candidate(0)!!.revision); assertEquals(2L, p.candidate(1)!!.revision) }
            val saved = it.encode()
            try { KillTokenRotation.decode(saved, scope).use { restored ->
                assertArrayEquals(next, restored.prepare(remote) { error("third candidate") }.registrationBytes())
                restored.poolPair().use { p -> assertEquals(2L, p.candidate(1)!!.revision) }
            } } finally { saved.fill(0) }
            it.observe(remote.copy(hash = "f".repeat(64)))
            it.poolPair().use { p -> assertNull(p.candidate(0)); assertNull(p.candidate(1)) }
            assertFalse(it.progress().serverRegistrationAllowed); assertFalse(it.progress().deletionReady)
        }
        reject(VaultError.STALE) { state.poolPair() }
    }
}
