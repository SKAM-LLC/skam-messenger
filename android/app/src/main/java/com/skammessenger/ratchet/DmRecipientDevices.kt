package com.skammessenger.ratchet

/** Public identity material only. Discovery is separate from one-time-key acquisition. */
internal class RawRecipientDevice(val device: String, val epoch: Long, val certText: String, val certSig: String)
/** [cached]: rebuilt from this phone's own pins, not the server's reply (links without the internet: the server cannot be
 * reached and the contact is nearby); only devices with a session are written to then. */
internal class RawRecipientDevices(val account: String, val revision: Long, val listText: String, val listSig: String,
                                   val devices: List<RawRecipientDevice>, val cached: Boolean = false)
internal interface DmV2RecipientTransport {
    fun recipientDevices(account: String): RawRecipientDevices
}

/** The signed complete active set is the routing authority; a server cannot silently drop a device.
 * Call inside the caller's native transaction so failed validation rolls back every new registry pin.
 * This operation neither touches Olm sessions nor chooses/pins a chat protocol floor.
 */
internal object DmV2Recipients {
    private const val SKEW_MS = 300000L
    fun verifyIn(tx: DeviceRegistryTx, raw: RawRecipientDevices, expectedAccount: String,
                 registry: DeviceRegistry, now: Long = System.currentTimeMillis()): List<VerifiedPeerDevice> {
        fun reject(code: String): Nothing = throw DeviceIdentityException(code)
        if (raw.account != expectedAccount) reject("scope")
        val list = registry.acceptListIn(tx, expectedAccount, raw.listText.toByteArray(Charsets.UTF_8), raw.listSig)
        if (list.revision != raw.revision) reject("revision")
        if (list.issued.toEpochMilli() > now + SKEW_MS) reject("time")
        val active = list.devices.filter { it.status == "active" }
        if (active.isEmpty() || active.size != raw.devices.size) reject("incomplete-devices")
        return active.zip(raw.devices).map { (entry, material) ->
            if (entry.device != material.device || entry.epoch != material.epoch) reject("device-set")
            val cert = registry.acceptCertificateIn(tx, expectedAccount, material.certText.toByteArray(Charsets.UTF_8), material.certSig)
            if (cert.device != entry.device || cert.epoch != entry.epoch) reject("scope")
            if (cert.issued.toEpochMilli() > now + SKEW_MS || cert.expires.toEpochMilli() < now - SKEW_MS) reject("time")
            if ("olm-v1" !in cert.capabilities || "storage-ack-v1" !in cert.capabilities ||
                cert.olmCurve25519 == null || cert.olmEd25519 == null) reject("capability")
            registry.peerDeviceIn(tx, expectedAccount, cert.device) ?: reject("stale-certificate")
        }
    }
    fun verify(raw: RawRecipientDevices, expectedAccount: String, registry: DeviceRegistry,
               now: Long = System.currentTimeMillis()): List<VerifiedPeerDevice> =
        registry.transaction { verifyIn(this, raw, expectedAccount, registry, now) }
}
