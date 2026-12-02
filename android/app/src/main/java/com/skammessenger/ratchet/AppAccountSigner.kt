package com.skammessenger.ratchet

import com.skammessenger.CryptoPlugin

/**
 * The only things the account key may sign natively for v2: this account's device certificate or device list for this
 * server, and this account's own exit statement from a v2 group of this server, as exact bytes that already parsed strictly. Built only through [of]; CryptoPlugin
 * accepts nothing else (no arbitrary message, no other domain, no other account).
 */
internal class DeviceIdentitySigningRequest private constructor(val domain: String, val account: String, private val bytes: ByteArray) {
    fun signingInput(): ByteArray = DmV2Wire.signedInput(domain, bytes)

    companion object {
        fun of(domain: String, bytes: ByteArray, account: String, server: String): DeviceIdentitySigningRequest {
            when (domain) {
                DmV2Wire.DEVICE_DOMAIN -> DeviceIdentity.parseCertificate(bytes).let { require(it.account == account && it.server == server) { "certificate scope" } }
                DmV2Wire.DEVICE_LIST_DOMAIN -> DeviceIdentity.parseDeviceList(bytes).let { require(it.account == account && it.server == server) { "device list scope" } }
                GroupRosterV2Wire.EXIT_DOMAIN -> GroupRosterV2Wire.parseExitStatement(bytes).let { st ->
                    try { require(st.account == account && st.server == server) { "exit statement scope" } } finally { st.bytes.fill(0) }
                }
                else -> throw IllegalArgumentException("domain not allowed for the account key")
            }
            return DeviceIdentitySigningRequest(domain, account, bytes.copyOf())
        }
        /** This account's own kill-token registration - exact bytes built natively
         * by its rotation journal (KillTokenSigningRequest), never bytes from the page. */
        const val KILL_TOKEN_DOMAIN = "SKAM-kill-token-v1:"
        fun ofKillToken(request: com.skammessenger.history.KillTokenSigningRequest, account: String, server: String): DeviceIdentitySigningRequest {
            require(request.scope.account == account && request.scope.server == server) { "kill token scope" }
            return DeviceIdentitySigningRequest(KILL_TOKEN_DOMAIN, account, request.registrationBytes())
        }
    }
}

/** [AccountSigner] over the unlocked identity in CryptoPlugin; fails if the app is locked or another account is signed in. */
internal class AppAccountSigner(override val account: String, private val server: String, private val crypto: () -> CryptoPlugin?, private val identity:com.skammessenger.NativeIdentitySession?=null) : AccountSigner {
    override fun sign(domain: String, bytes: ByteArray): String {
        val plugin = crypto() ?: throw IllegalStateException("ключи не разблокированы")
        return plugin.signDeviceIdentityForNative(DeviceIdentitySigningRequest.of(domain, bytes, account, server),identity)
    }
}
