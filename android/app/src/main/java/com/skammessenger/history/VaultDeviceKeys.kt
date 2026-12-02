package com.skammessenger.history

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keystore key of the opening without a code:
 * AES-256-GCM with the protection of the vault's own keys (VaultKeystore.create) and NO user authentication - a validity
 * window would prompt, and removing the screen lock would invalidate the key for good. BOUND: setUnlockedDeviceRequired on
 * API 35+ with a secure lock screen, so the hardware refuses while the phone is locked; UNBOUND otherwise, behind the
 * software deviceUnlocked() gate of every vault open. A failure is LOCKED (phone locked), CORRUPT (a tampered seal) or
 * UNAVAILABLE, never STALE: this key is the only opener of an account without a PIN, so nothing here drops its record.
 * Tests substitute a software key; the vault logic around it is the same. */
internal interface VaultDeviceKeys {
    /** Whether a BOUND key can be made now: API 35+, a secure lock screen, the phone unlocked. */
    fun boundAvailable(): Boolean
    fun create(alias: String, bound: Boolean)
    /** iv + AES-GCM of [plain] under [aad]. */
    fun wrap(alias: String, plain: ByteArray, aad: ByteArray): ByteArray
    fun unwrap(alias: String, packed: ByteArray, aad: ByteArray): ByteArray
    fun contains(alias: String): Boolean
    fun delete(alias: String)

    class System(private val context: Context) : VaultDeviceKeys {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        private fun guard() = context.getSystemService(KeyguardManager::class.java)
        private fun unlocked() = !guard().isDeviceLocked
        override fun boundAvailable() = Build.VERSION.SDK_INT >= 35 && guard().isDeviceSecure && unlocked()
        override fun contains(alias: String) = store().containsAlias(alias)
        override fun create(alias: String, bound: Boolean) {
            VaultFormat.id(alias)
            demand(!contains(alias), VaultError.CONFLICT)
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            if (bound) {
                if (Build.VERSION.SDK_INT < 35) throw VaultException(VaultError.UNAVAILABLE)
                demand(unlocked(), VaultError.LOCKED)
                spec.setUnlockedDeviceRequired(true)
            }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
        }
        private fun key(alias: String): SecretKey {
            VaultFormat.id(alias)
            return (store().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: throw VaultException(VaultError.UNAVAILABLE)
        }
        /** A key or Keystore failure keeps the record: LOCKED while the phone is locked, UNAVAILABLE otherwise. */
        private fun <T> keystore(body: () -> T): T = try { body() }
            catch (_: javax.crypto.AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch (_: java.security.GeneralSecurityException) { throw VaultException(if (unlocked()) VaultError.UNAVAILABLE else VaultError.LOCKED) }
            catch (_: java.security.ProviderException) { throw VaultException(if (unlocked()) VaultError.UNAVAILABLE else VaultError.LOCKED) }
        override fun wrap(alias: String, plain: ByteArray, aad: ByteArray): ByteArray = keystore {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(alias)) // Provider generates a fresh IV.
            cipher.updateAAD(aad)
            cipher.iv + cipher.doFinal(plain)
        }
        override fun unwrap(alias: String, packed: ByteArray, aad: ByteArray): ByteArray {
            demand(packed.size > 12 + 16)
            return keystore {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
                cipher.updateAAD(aad)
                cipher.doFinal(packed, 12, packed.size - 12)
            }
        }
        override fun delete(alias: String) {
            VaultFormat.id(alias); store().deleteEntry(alias); demand(!contains(alias), VaultError.UNAVAILABLE)
        }
    }
}

/** The plaintext meta `device-unlock`: pack(1, tier, alias, iv + AES-GCM)
 * - the biometric record's shape plus the key's tier. It shows only that this phone opens its one account without a code
 * (without a PIN there is exactly one account, so this is accepted); which slot it opens is inside the ciphertext, sealed
 * under [aad] = context("device-unlock-v1", install, alias). Pure codec: no Keystore, SQL or slot access. */
internal class VaultDeviceRecord(val tier: Int, val alias: String, val sealed: ByteArray) {
    /** The sealed plaintext: binding(s, "device"), the position, its generation and the slot's inner capsule. */
    class Body(val bound: ByteArray, val index: Int, val generation: ByteArray, val inner: ByteArray) {
        fun wipe() { bound.fill(0); generation.fill(0); inner.fill(0) }
    }
    companion object {
        const val VERSION = 1
        const val UNBOUND = 0
        const val BOUND = 1
        private val ALIAS = Regex("[0-9a-f]{64}")
        fun encode(tier: Int, alias: String, sealed: ByteArray): ByteArray {
            demand(tier == UNBOUND || tier == BOUND, VaultError.INVALID); VaultFormat.id(alias)
            demand(sealed.size > 12 + 16 && sealed.size <= 8192, VaultError.INVALID)
            return VaultFormat.pack { int(VERSION); int(tier); text(alias); bytes(sealed) }
        }
        fun decode(raw: ByteArray): VaultDeviceRecord {
            val d = VaultFormat.Decoder(raw); demand(d.int() == VERSION)
            val tier = d.int(); demand(tier == UNBOUND || tier == BOUND)
            val alias = d.text(64); val sealed = d.bytes(8192)
            try { d.end(); demand(ALIAS.matches(alias) && sealed.size > 12 + 16) } catch (e: Throwable) { sealed.fill(0); throw e }
            return VaultDeviceRecord(tier, alias, sealed)
        }
        fun aad(install: ByteArray, alias: String): ByteArray {
            demand(install.size == 32, VaultError.INVALID); VaultFormat.id(alias)
            return VaultFormat.context("device-unlock-v1", install, alias.toByteArray(Charsets.UTF_8))
        }
        fun body(bound: ByteArray, index: Int, generation: ByteArray, inner: ByteArray): ByteArray {
            demand(index in 0 until VaultFormat.SLOTS && generation.size == 32 && bound.isNotEmpty() && inner.isNotEmpty(), VaultError.INVALID)
            return VaultFormat.pack { bytes(bound); int(index); bytes(generation); bytes(inner) }
        }
        /** The same field bounds as the biometric plaintext. A malformed body is CORRUPT: it keeps the record. */
        fun decodeBody(plain: ByteArray): Body {
            val d = VaultFormat.Decoder(plain)
            val bound = d.bytes(1024); val index = d.int(); val generation = d.bytes(32)
            val inner = try { d.bytes(8192) } catch (e: Throwable) { bound.fill(0); generation.fill(0); throw e }
            val body = Body(bound, index, generation, inner)
            try { d.end(); demand(index in 0 until VaultFormat.SLOTS && generation.size == 32) } catch (e: Throwable) { body.wipe(); throw e }
            return body
        }
        /** The header code of an account without an opening PIN: hex(HMAC-SHA256(identity seed, context("device-header-v1",
         * install))), 64 characters. Derived on each use from the account's own seed and never stored, so the header stays a
         * normal code header (the same four-slot pass) and the recovery words can derive it again on this installation. */
        fun headerCode(seed: ByteArray, install: ByteArray): CharArray {
            demand(seed.size == 32 && install.size == 32, VaultError.INVALID)
            val context = VaultFormat.context("device-header-v1", install)
            val mac = try { VaultFormat.hmac(seed, context) } finally { context.fill(0) }
            try {
                val digits = "0123456789abcdef"
                return CharArray(mac.size * 2) { i -> digits[(mac[i / 2].toInt() shr (if (i % 2 == 0) 4 else 0)) and 15] }
            } finally { mac.fill(0) }
        }
    }
}
