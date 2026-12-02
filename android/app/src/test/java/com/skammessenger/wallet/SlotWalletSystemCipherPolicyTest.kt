package com.skammessenger.wallet

import android.security.keystore.KeyProperties
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class SlotWalletSystemCipherPolicyTest {
    private val strong = KeyProperties.AUTH_BIOMETRIC_STRONG
    private val credential = KeyProperties.AUTH_DEVICE_CREDENTIAL
    private val valid = SlotWalletSystemCipher.Metadata(
        alias = "skam_wallet_v1",
        algorithm = KeyProperties.KEY_ALGORITHM_AES,
        keySize = 256,
        purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        blockModes = setOf(KeyProperties.BLOCK_MODE_GCM),
        encryptionPaddings = setOf(KeyProperties.ENCRYPTION_PADDING_NONE),
        userAuthenticationRequired = true,
        userAuthenticationValidityDurationSeconds = -1,
        userAuthenticationType = strong or credential,
    )

    @Test fun acceptsLegacySystemKeyAndEachPermittedAuthenticationType() {
        assertTrue(SlotWalletSystemCipher.isAllowed(valid))
        assertTrue(SlotWalletSystemCipher.isAllowed(valid.copy(userAuthenticationType = strong)))
        assertTrue(SlotWalletSystemCipher.isAllowed(valid.copy(userAuthenticationType = credential)))
        assertTrue(SlotWalletSystemCipher.isAllowed(
            valid.copy(purposes = KeyProperties.PURPOSE_DECRYPT)))
    }

    @Test fun rejectsQaAndOtherAliases() {
        for (alias in listOf("skam_wallet_local_qa_open_v1", "", "skam_wallet_v1_other")) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(alias = alias)))
        }
    }

    @Test fun rejectsAuthenticationFreeKeys() {
        assertFalse(SlotWalletSystemCipher.isAllowed(
            valid.copy(userAuthenticationRequired = false)))
    }

    @Test fun requiresDocumentedPerUseDuration() {
        for (duration in listOf(-2, 0, 1, 30, Int.MAX_VALUE)) {
            assertFalse(SlotWalletSystemCipher.isAllowed(
                valid.copy(userAuthenticationValidityDurationSeconds = duration)))
        }
    }

    @Test fun translatesKeystore2PerUseZeroWithoutAcceptingTimedGrants() {
        for (rawDuration in listOf(-1, 0)) {
            val duration = SlotWalletSystemCipher.normalizeAuthenticationDurationSeconds(rawDuration)
            assertEquals(-1, duration)
            assertTrue(SlotWalletSystemCipher.isAllowed(
                valid.copy(userAuthenticationValidityDurationSeconds = duration)))
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(
                userAuthenticationRequired = false,
                userAuthenticationValidityDurationSeconds = duration,
            )))
        }
        for (rawDuration in listOf(-2, 1, 30, Int.MAX_VALUE)) {
            val duration = SlotWalletSystemCipher.normalizeAuthenticationDurationSeconds(rawDuration)
            assertEquals(rawDuration, duration)
            assertFalse(SlotWalletSystemCipher.isAllowed(
                valid.copy(userAuthenticationValidityDurationSeconds = duration)))
        }
    }

    @Test fun rejectsEmptyAndExtraAuthenticationTypes() {
        for (type in listOf(0, 4, strong or 4, credential or 4, strong or credential or 4, -1)) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(userAuthenticationType = type)))
        }
    }

    @Test fun rejectsMissingWrongAndAdditionalModes() {
        for (modes in listOf(emptySet(), setOf("CBC"), setOf("GCM", "CBC"))) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(blockModes = modes)))
        }
    }

    @Test fun rejectsMissingWrongAndAdditionalPaddings() {
        for (paddings in listOf(emptySet(), setOf("PKCS7Padding"), setOf("NoPadding", "PKCS7Padding"))) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(encryptionPaddings = paddings)))
        }
    }

    @Test fun rejectsOtherKeySizesAndAlgorithms() {
        for (size in listOf(0, 128, 192, 512)) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(keySize = size)))
        }
        for (algorithm in listOf("", "RSA", "DES", "aes")) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(algorithm = algorithm)))
        }
    }

    @Test fun rejectsKeysWithoutDecryptAndUnrelatedPurposes() {
        for (purposes in listOf(
            0,
            KeyProperties.PURPOSE_ENCRYPT,
            KeyProperties.PURPOSE_SIGN,
            KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_SIGN,
            -1,
        )) {
            assertFalse(SlotWalletSystemCipher.isAllowed(valid.copy(purposes = purposes)))
        }
    }
}
