package com.skammessenger.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Opening without a code: the plaintext record
 * `device-unlock` (pack(1, tier, alias, iv + GCM)), its AAD, the sealed body's bounds, and the header code derived from the
 * identity seed - deterministic, bound to the installation, never anything stored. Pure codec: no Keystore or SQL. */
class VaultDeviceRecordCodecTest {
    private val alias = "a".repeat(64)
    private val sealed = ByteArray(12 + 16 + 40) { (it * 7).toByte() }
    private fun reject(code: VaultError, action: () -> Unit) {
        try { action(); fail("Expected $code") } catch (e: VaultException) { assertEquals(code, e.code) }
    }
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun recordRoundTripsBothTiers() {
        for (tier in listOf(VaultDeviceRecord.UNBOUND, VaultDeviceRecord.BOUND)) {
            val decoded = VaultDeviceRecord.decode(VaultDeviceRecord.encode(tier, alias, sealed))
            assertEquals(tier, decoded.tier); assertEquals(alias, decoded.alias); assertArrayEquals(sealed, decoded.sealed)
        }
        // The exact public layout: version, tier, alias, sealed - nothing else (no slot index, no account).
        val raw = VaultDeviceRecord.encode(VaultDeviceRecord.BOUND, alias, sealed)
        assertArrayEquals(VaultFormat.pack { int(1); int(1); text(alias); bytes(sealed) }, raw)
    }
    @Test fun recordRefusesWrongTierAliasSealAndTrailingBytes() {
        reject(VaultError.INVALID) { VaultDeviceRecord.encode(2, alias, sealed) }
        reject(VaultError.INVALID) { VaultDeviceRecord.encode(VaultDeviceRecord.BOUND, "A".repeat(64), sealed) }
        reject(VaultError.INVALID) { VaultDeviceRecord.encode(VaultDeviceRecord.BOUND, alias, ByteArray(28)) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decode(VaultFormat.pack { int(2); int(0); text(alias); bytes(sealed) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decode(VaultFormat.pack { int(1); int(5); text(alias); bytes(sealed) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decode(VaultFormat.pack { int(1); int(0); text("x".repeat(64)); bytes(sealed) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decode(VaultFormat.pack { int(1); int(0); text(alias); bytes(ByteArray(28)) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decode(VaultDeviceRecord.encode(0, alias, sealed) + byteArrayOf(0)) }
    }
    @Test fun aadBindsTheInstallationAndTheAlias() {
        val install = ByteArray(32) { 2 }
        val aad = VaultDeviceRecord.aad(install, alias)
        assertArrayEquals(VaultFormat.context("device-unlock-v1", install, alias.toByteArray(Charsets.UTF_8)), aad)
        assertArrayEquals(aad, VaultDeviceRecord.aad(install.copyOf(), alias))
        assertFalse(aad.contentEquals(VaultDeviceRecord.aad(ByteArray(32) { 3 }, alias)))
        assertFalse(aad.contentEquals(VaultDeviceRecord.aad(install, "b".repeat(64))))
        // Never the fingerprint's AAD for the same alias.
        assertFalse(aad.contentEquals(VaultFormat.context("biometric-unlock-v1", install, alias.toByteArray(Charsets.UTF_8))))
        reject(VaultError.INVALID) { VaultDeviceRecord.aad(ByteArray(31), alias) }
    }
    @Test fun bodyRoundTripsWithinTheBiometricBounds() {
        val bound = ByteArray(200) { 1 }; val generation = ByteArray(32) { 9 }; val inner = ByteArray(300) { 4 }
        val body = VaultDeviceRecord.decodeBody(VaultDeviceRecord.body(bound, 3, generation, inner))
        assertArrayEquals(bound, body.bound); assertEquals(3, body.index); assertArrayEquals(generation, body.generation); assertArrayEquals(inner, body.inner)
        body.wipe(); assertTrue(body.inner.all { it == 0.toByte() } && body.bound.all { it == 0.toByte() })
        reject(VaultError.INVALID) { VaultDeviceRecord.body(bound, 4, generation, inner) }
        reject(VaultError.INVALID) { VaultDeviceRecord.body(bound, 0, ByteArray(31), inner) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decodeBody(VaultFormat.pack { bytes(bound); int(4); bytes(generation); bytes(inner) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decodeBody(VaultFormat.pack { bytes(bound); int(0); bytes(ByteArray(16)); bytes(inner) }) }
        reject(VaultError.CORRUPT) { VaultDeviceRecord.decodeBody(VaultFormat.pack { bytes(bound); int(0); bytes(generation); bytes(inner) } + byteArrayOf(1)) }
    }
    @Test fun headerCodeIsDeterministicAndPinned() {
        val seed = ByteArray(32) { 1 }; val install = ByteArray(32) { 2 }
        val code = VaultDeviceRecord.headerCode(seed, install)
        // Pinned: an existing account's header opens only with exactly this code; it may never change.
        assertEquals("6e48834d13f32d0572e8af13d53de36645e0d7f2803d0b616df80baf3a9a1fb8", String(code))
        assertEquals(String(code), String(VaultDeviceRecord.headerCode(seed.copyOf(), install.copyOf())))
        val counting = ByteArray(32) { it.toByte() }; val other = ByteArray(32) { 0xab.toByte() }
        assertEquals("ee04c999caa46dc03dbc33d80b2231d439ae98727e691b9eb7969f4c2ccf6f42", String(VaultDeviceRecord.headerCode(counting, other)))
        // The same as the platform HMAC over the vault's own context; inputs untouched.
        val reference = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(seed, "HmacSHA256")); doFinal(VaultFormat.context("device-header-v1", install)) }
        assertEquals(VaultFormat.hex(reference), String(code))
        assertTrue(seed.all { it == 1.toByte() } && install.all { it == 2.toByte() })
        assertArrayEquals(hex(String(code)), reference)
    }
    @Test fun headerCodeDependsOnSeedAndInstallation() {
        val seed = ByteArray(32) { 1 }; val install = ByteArray(32) { 2 }
        val code = String(VaultDeviceRecord.headerCode(seed, install))
        assertFalse(code == String(VaultDeviceRecord.headerCode(ByteArray(32) { 5 }, install)))
        assertFalse(code == String(VaultDeviceRecord.headerCode(seed, ByteArray(32) { 3 })))
        assertTrue(code.matches(Regex("[0-9a-f]{64}")))
        // A valid vault code: 64 strict UTF-8 bytes within the bound.
        assertEquals(64, VaultFormat.code(code.toCharArray()).size)
        reject(VaultError.INVALID) { VaultDeviceRecord.headerCode(ByteArray(31), install) }
        reject(VaultError.INVALID) { VaultDeviceRecord.headerCode(seed, ByteArray(33)) }
    }
}
