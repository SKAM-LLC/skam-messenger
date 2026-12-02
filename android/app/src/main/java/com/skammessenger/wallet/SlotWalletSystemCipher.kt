package com.skammessenger.wallet

import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/** Prepares a per-use system-auth operation; the caller must authorize this exact cipher. */
internal object SlotWalletSystemCipher {
    private const val KEY_ALIAS = "skam_wallet_v1"
    private const val PROVIDER = "AndroidKeyStore"
    private const val UNAVAILABLE = "Wallet authorization unavailable"

    internal data class Metadata(
        val alias: String,
        val algorithm: String,
        val keySize: Int,
        val purposes: Int,
        val blockModes: Set<String>,
        val encryptionPaddings: Set<String>,
        val userAuthenticationRequired: Boolean,
        val userAuthenticationValidityDurationSeconds: Int,
        val userAuthenticationType: Int,
    )

    /** Uses KeyInfo's documented -1 representation of authentication for every use. */
    internal fun isAllowed(metadata: Metadata): Boolean {
        // Pure metadata bitmask: SDK AUTH_DEVICE_CREDENTIAL=1, AUTH_BIOMETRIC_STRONG=2.
        // No API-30 getter is called here; live getters below are behind the SDK check.
        val allowedAuth = 3
        val allowedPurposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        return metadata.alias == KEY_ALIAS &&
            metadata.algorithm == KeyProperties.KEY_ALGORITHM_AES &&
            metadata.keySize == 256 &&
            metadata.purposes and KeyProperties.PURPOSE_DECRYPT != 0 &&
            metadata.purposes and allowedPurposes.inv() == 0 &&
            metadata.blockModes == setOf(KeyProperties.BLOCK_MODE_GCM) &&
            metadata.encryptionPaddings == setOf(KeyProperties.ENCRYPTION_PADDING_NONE) &&
            metadata.userAuthenticationRequired &&
            metadata.userAuthenticationValidityDurationSeconds == -1 &&
            metadata.userAuthenticationType != 0 &&
            metadata.userAuthenticationType and allowedAuth.inv() == 0
    }

    internal fun normalizeAuthenticationDurationSeconds(duration: Int): Int =
        // Keystore2 omits AUTH_TIMEOUT for generation timeout 0 and reports KeyInfo duration 0.
        // This is per-use authentication, documented by KeyInfo as -1, never a timed grant.
        if (duration == 0) -1 else duration

    fun begin(envelope: WalletEnvelope): Cipher {
        try {
            if (Build.VERSION.SDK_INT < 30) throw IllegalStateException(UNAVAILABLE)
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            val key = store.getKey(KEY_ALIAS, null) as? SecretKey
                ?: throw IllegalStateException(UNAVAILABLE)
            val info = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
                .getKeySpec(key, KeyInfo::class.java) as KeyInfo
            val metadata = Metadata(
                alias = info.keystoreAlias,
                algorithm = key.algorithm,
                keySize = info.keySize,
                purposes = info.purposes,
                blockModes = info.blockModes.toSet(),
                encryptionPaddings = info.encryptionPaddings.toSet(),
                userAuthenticationRequired = info.isUserAuthenticationRequired,
                userAuthenticationValidityDurationSeconds =
                    normalizeAuthenticationDurationSeconds(info.userAuthenticationValidityDurationSeconds),
                userAuthenticationType = info.userAuthenticationType,
            )
            if (!isAllowed(metadata)) throw IllegalStateException(UNAVAILABLE)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv()))
            }
        } catch (_: Exception) {
            throw IllegalStateException(UNAVAILABLE)
        } catch (_: LinkageError) {
            throw IllegalStateException(UNAVAILABLE)
        }
    }
}
