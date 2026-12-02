package com.skammessenger.history

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyStore
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The key of the background opener.
 * Each opening of an account (its code, fingerprint or the opening without a code) seals that slot's header under a NEW
 * key of this kind, valid for [NativeHistoryStore.BACKGROUND_WINDOW_MS] from that moment; the old one is retired. While it
 * is valid, a push lets the closed app open the account for intake only (NativeHistoryStore.unlockWithBackground), also
 * while the phone itself is locked - so, unlike the vault's own READ key, it is NOT setUnlockedDeviceRequired and asks no
 * user authentication. What bounds it instead: the validity end the Keystore itself enforces, the record's own end checked
 * at every use, and its deletion on expiry, reboot, a duress code, an erased slot or the switch turned off.
 * StrongBox when the phone has one. Tests substitute a software key; the vault logic around it is the same. */
internal interface VaultBackgroundKeys {
    /** A fresh key usable until [until] (wall clock, ms). */
    fun create(alias: String, until: Long)
    /** iv + AES-GCM of [plain] under [aad]. */
    fun wrap(alias: String, plain: ByteArray, aad: ByteArray): ByteArray
    fun unwrap(alias: String, packed: ByteArray, aad: ByteArray): ByteArray
    fun contains(alias: String): Boolean
    fun delete(alias: String)

    class System : VaultBackgroundKeys {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        override fun contains(alias: String) = store().containsAlias(alias)
        override fun create(alias: String, until: Long) {
            VaultFormat.id(alias)
            demand(!contains(alias), VaultError.CONFLICT)
            demand(until > java.lang.System.currentTimeMillis(), VaultError.INVALID)
            fun spec(strongBox: Boolean): KeyGenParameterSpec {
                val b = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeyValidityForOriginationEnd(Date(until)).setKeyValidityForConsumptionEnd(Date(until))
                if (strongBox && Build.VERSION.SDK_INT >= 28) b.setIsStrongBoxBacked(true)
                return b.build()
            }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            try { generator.init(spec(true)); generator.generateKey() }
            catch (_: StrongBoxUnavailableException) { generator.init(spec(false)); generator.generateKey() }
            catch (_: java.security.ProviderException) {
                // Some StrongBox chips refuse a validity window; the TEE key keeps the same bounds.
                if (contains(alias)) store().deleteEntry(alias)
                generator.init(spec(false)); generator.generateKey()
            }
        }
        private fun key(alias: String): SecretKey {
            VaultFormat.id(alias)
            return (store().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: throw VaultException(VaultError.UNAVAILABLE)
        }
        /** A tampered seal is CORRUPT; an expired, deleted or refusing key UNAVAILABLE (the caller drops the record). */
        private fun <T> keystore(body: () -> T): T = try { body() }
            catch (_: javax.crypto.AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch (_: java.security.GeneralSecurityException) { throw VaultException(VaultError.UNAVAILABLE) }
            catch (_: java.security.ProviderException) { throw VaultException(VaultError.UNAVAILABLE) }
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

/** The plaintext meta `background-unlock`: pack(1, alias, until, iv + AES-GCM). It shows that an account of this phone was
 * opened within the window (the time it ends); which slot is inside the ciphertext, sealed under [aad] =
 * context("background-unlock-v1", install, alias, part). Pure codec: no Keystore, SQL or slot access. */
internal class VaultBackgroundRecord(val alias: String, val until: Long, val sealed: ByteArray,
    /** Review 2026-11-22: the boot it was sealed in (a restart ends it even before BOOT_COMPLETED is handled) and its
     * elapsedRealtime then (a clock set back does not extend the window). */
    val boot: Int = -1, val sealedAt: Long = -1) {
    /** The sealed plaintext: binding(s, "background"), the position, its generation and the intake bundle. */
    class Body(val bound: ByteArray, val index: Int, val generation: ByteArray, val bundle: ByteArray) {
        fun wipe() { bound.fill(0); generation.fill(0); bundle.fill(0) }
    }
    companion object {
        const val VERSION = 1
        private val ALIAS = Regex("[0-9a-f]{64}")
        fun encode(alias: String, until: Long, sealed: ByteArray, boot: Int, sealedAt: Long): ByteArray {
            VaultFormat.id(alias); demand(until > 0 && sealedAt >= 0, VaultError.INVALID)
            demand(sealed.size > 12 + 16 && sealed.size <= MAX_SEALED, VaultError.INVALID)
            return VaultFormat.pack { int(VERSION); text(alias); long(until); int(boot); long(sealedAt); bytes(sealed) }
        }
        fun decode(raw: ByteArray): VaultBackgroundRecord {
            val d = VaultFormat.Decoder(raw); demand(d.int() == VERSION)
            val alias = d.text(64); val until = d.long(); val boot = d.int(); val sealedAt = d.long(); val sealed = d.bytes(MAX_SEALED)
            try { d.end(); demand(ALIAS.matches(alias) && until > 0 && sealedAt >= 0 && sealed.size > 12 + 16) } catch (e: Throwable) { sealed.fill(0); throw e }
            return VaultBackgroundRecord(alias, until, sealed, boot, sealedAt)
        }
        /** This boot's number (Settings.Global.BOOT_COUNT); -1 where the phone does not say. */
        fun bootCount(context: android.content.Context): Int =
            runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT) }.getOrDefault(-1)
        const val MAX_SEALED = 16384
        fun aad(install: ByteArray, alias: String, part: String = "record"): ByteArray {
            demand(install.size == 32, VaultError.INVALID); VaultFormat.id(alias)
            return VaultFormat.context("background-unlock-v1", install, alias.toByteArray(Charsets.UTF_8), part.toByteArray(Charsets.UTF_8))
        }
        fun body(bound: ByteArray, index: Int, generation: ByteArray, bundle: ByteArray): ByteArray {
            demand(index in 0 until VaultFormat.SLOTS && generation.size == 32 && bound.isNotEmpty() && bundle.isNotEmpty(), VaultError.INVALID)
            return VaultFormat.pack { bytes(bound); int(index); bytes(generation); bytes(bundle) }
        }
        /** A malformed body is CORRUPT (the caller drops the record: it is never an account's only opener). */
        fun decodeBody(plain: ByteArray): Body {
            val d = VaultFormat.Decoder(plain)
            val bound = d.bytes(1024); val index = d.int(); val generation = d.bytes(32)
            val bundle = try { d.bytes(MAX_SEALED) } catch (e: Throwable) { bound.fill(0); generation.fill(0); throw e }
            val body = Body(bound, index, generation, bundle)
            try { d.end(); demand(index in 0 until VaultFormat.SLOTS && generation.size == 32) } catch (e: Throwable) { body.wipe(); throw e }
            return body
        }
    }
}

/** What a background session holds: the slot's record keys (history, index,
 * inbox) and only the derivations intake needs - the message namespace's keys, the Olm pickle key, the group and media
 * domains - never the slot root, from which the wallet's and the account identity's keys come; plus the seed of the
 * intake key the server lets fetch and acknowledge only. Pure codec. */
internal object VaultBackgroundBundle {
    private const val VERSION = 1
    private const val MAX_DERIVED = 16
    class Decoded(val secrets: SlotSecrets, val intakeSeed: ByteArray) : java.io.Closeable {
        override fun close() { secrets.close(); intakeSeed.fill(0) }
    }
    /** [derived]: (context, key) pairs. */
    fun encode(k: SlotSecrets, derived: List<Pair<ByteArray, ByteArray>>, intakeSeed: ByteArray): ByteArray {
        demand(k.kind == 1 && k.restricted == null && derived.size in 1..MAX_DERIVED && intakeSeed.size == 32, VaultError.INVALID)
        return VaultFormat.pack {
            int(VERSION); text(k.account.server); text(k.account.account)
            bytes(k.history); bytes(k.index); bytes(k.inboxPublic); bytes(k.inboxSecret)
            int(derived.size)
            derived.forEach { (context, key) -> val digest = VaultFormat.digest(context); try { bytes(digest) } finally { digest.fill(0) }; bytes(key) }
            bytes(intakeSeed)
        }
    }
    fun decode(raw: ByteArray): Decoded {
        val d = VaultFormat.Decoder(raw); demand(d.int() == VERSION)
        val account = HistoryAccount(d.text(256), d.text(43))
        val parts = ArrayList<ByteArray>()
        val restricted = HashMap<String, ByteArray>()
        try {
            repeat(4) { parts.add(d.bytes(32)) }
            val count = d.int(); demand(count in 1..MAX_DERIVED)
            repeat(count) {
                val digest = d.bytes(32); demand(digest.size == 32)
                val key = d.bytes(32); demand(key.size == 32)
                restricted[VaultFormat.hex(digest)] = key; digest.fill(0)
            }
            val seed = d.bytes(32); d.end(); demand(seed.size == 32 && parts.all { it.size == 32 })
            return Decoded(SlotSecrets(1, account, ByteArray(32), parts[0], parts[1], parts[2], parts[3], restricted), seed)
        } catch (e: Throwable) { parts.forEach { it.fill(0) }; restricted.values.forEach { it.fill(0) }; throw e }
    }
}
