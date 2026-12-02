package com.skammessenger.wallet

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** A SKAM-sealed wallet's own fingerprint key (independent review 2026-10-18): an RSA key in the phone's Keystore whose
 * private half decrypts only after a strong-biometric prompt for that one operation, and is invalidated by a new enrolled
 * fingerprint. The main process wraps the wallet's seal key with its public half (no prompt needed); the wallet process
 * unwraps it after the account's own SKAM fingerprint. No account secret leaves the main process for the fingerprint. */
internal object WalletFingerKey {
    private const val PROVIDER = "AndroidKeyStore"
    private const val PREFIX = "skam_wallet_finger_"
    private const val TRANSFORMATION = "RSA/ECB/OAEPWithSHA-256AndMGF1Padding"
    private val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)

    private fun store() = KeyStore.getInstance(PROVIDER).apply { load(null) }
    private fun valid(alias: String) = alias.length in 20..64 && alias.startsWith(PREFIX) && alias.drop(PREFIX.length).all { it in '0'..'9' || it in 'a'..'f' }

    /** Main process, worker: a fresh key; its alias and public half. */
    fun create(): Pair<String, PublicKey> {
        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val alias = PREFIX + id.joinToString("") { "%02x".format(it) }
        try {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT)
                .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build()
            val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, PROVIDER).apply { initialize(spec) }.generateKeyPair()
            return alias to pair.public
        } catch (_: Exception) { delete(alias); throw VaultException(VaultError.UNAVAILABLE) }
    }

    /** Main process: [secret] wrapped with the key's public half (a public-key operation: no prompt). */
    fun wrap(public: PublicKey, secret: ByteArray): ByteArray = try {
        // A software copy of the public half: the Keystore provider would refuse OAEP with SHA-256 for an encryption it need not do.
        val software = java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(public.encoded))
        Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, software, OAEP) }.doFinal(secret)
    } catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }

    /** The private half's decryption cipher for a prompt's CryptoObject; STALE once a new fingerprint invalidated it,
     * UNAVAILABLE when it is gone. Initializing it needs no prompt, so the main process uses it to check the key too. */
    fun decryptCipher(alias: String): Cipher {
        if (!valid(alias)) throw VaultException(VaultError.INVALID)
        val key = try { store().getKey(alias, null) as? PrivateKey } catch (_: Exception) { null } ?: throw VaultException(VaultError.UNAVAILABLE)
        return try { Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, OAEP) } }
        catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) { throw VaultException(VaultError.STALE) }
        catch (_: Exception) { throw VaultException(VaultError.UNAVAILABLE) }
    }

    /** Whether the key is there and still valid (the main process, before trusting a wrap). */
    fun usable(alias: String): Boolean = try { decryptCipher(alias); true } catch (_: VaultException) { false }

    fun delete(alias: String) { if (valid(alias)) try { store().deleteEntry(alias) } catch (_: Exception) {} }
}
