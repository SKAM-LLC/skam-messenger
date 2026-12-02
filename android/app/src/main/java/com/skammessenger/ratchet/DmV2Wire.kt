package com.skammessenger.ratchet

/**
 * Byte-exact counterparts of public/js/device-identity.js and dm-v2-protocol.js
 * for the parts the client signs or verifies itself. Vectors:
 * scripts/fixtures/device-identity-v2.json (field `prekeyInput`).
 */
internal object DmV2Wire {
    const val DEVICE_DOMAIN = "SKAM-device-v2:"
    const val DEVICE_LIST_DOMAIN = "SKAM-device-list-v2:"
    const val STORAGE_ACK_DOMAIN = "SKAM-storage-ack-v2:"
    const val ENVELOPE_DOMAIN = "SKAM-dm-envelope-v2:"
    const val PREKEY_DOMAIN = "SKAM-dm-prekey-v2:"
    private val KEY_32 = com.skammessenger.history.IdShape.KEY_32
    private val ID_16 = com.skammessenger.history.IdShape.ID_16
    private val KEY_ID = Regex("[A-Za-z0-9+/_-]{1,32}")
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")

    /** domain + exact bytes: what every signer signs and every verifier checks. */
    fun signedInput(domain: String, bytes: ByteArray): ByteArray = domain.toByteArray(Charsets.UTF_8) + bytes

    /** What the Olm identity Ed25519 key signs for a published one-time or fallback key. */
    fun prekeyInput(server: String, account: String, device: String, epoch: Long, keyId: String, curve25519: String): ByteArray {
        require(ORIGIN.matches(server) && KEY_32.matches(account) && ID_16.matches(device) && epoch in 1..1_000_000_000L) { "prekey input field" }
        require(KEY_ID.matches(keyId) && KEY_32.matches(curve25519)) { "prekey input key" }
        return signedInput(PREKEY_DOMAIN, listOf(server, account, device, epoch.toString(), keyId, curve25519).joinToString("|").toByteArray(Charsets.UTF_8))
    }

    fun base64Url(bytes: ByteArray): String = android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
}
