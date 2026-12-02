package com.skammessenger.ratchet

/**
 * What this client remembers about OTHER accounts' devices: the newest device list
 * it has accepted per account, burned (device, epoch) pairs, and the certificates it
 * verified. Rules from the frozen document: list revisions only move forward, a
 * revoked epoch never comes back, and a certificate counts only while the pinned
 * list authorizes it. Persistence is behind [DeviceRegistryStore] so the phase-0
 * vault can own it; [MemoryDeviceRegistryStore] serves tests.
 */
internal interface DeviceRegistryStore {
    fun <T> transaction(block: DeviceRegistryTx.() -> T): T
}
internal interface DeviceRegistryTx {
    fun pinnedList(account: String): PinnedList?
    fun putPinnedList(account: String, list: DeviceList, signature: String)
    fun isBurned(account: String, device: String, epoch: Long): Boolean
    fun burn(account: String, device: String, epoch: Long)
    fun certificate(account: String, device: String): PinnedCertificate?
    fun putCertificate(account: String, cert: DeviceCertificate, signature: String)
}
internal class PinnedList(val list: DeviceList, val signature: String)
internal class PinnedCertificate(val cert: DeviceCertificate, val signature: String)
/** A peer device the engine and transport may trust right now. */
internal class VerifiedPeerDevice(val account: String, val device: String, val epoch: Long, val signingKey: String, val olmCurve25519: ByteArray?, val cert: DeviceCertificate)

internal class DeviceRegistry(private val store: DeviceRegistryStore, private val server: String) {
    fun <T> transaction(block: DeviceRegistryTx.() -> T): T = store.transaction(block)

    private fun fail(code: String): Nothing = throw DeviceIdentityException(code)

    /** Accepts a signed device list for [account]; refuses rollback, revision reuse and reactivation of burned epochs. */
    fun acceptList(account: String, listBytes: ByteArray, signature: String): DeviceList = store.transaction { acceptListIn(this, account, listBytes, signature) }

    /** Participate in the caller's single native commit, rather than starting a nested transaction. */
    fun acceptListIn(tx: DeviceRegistryTx, account: String, listBytes: ByteArray, signature: String): DeviceList = with(tx) {
        if (!DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN, listBytes, signature, account)) fail("signature")
        val list = DeviceIdentity.parseDeviceList(listBytes)
        if (list.server != server || list.account != account) fail("scope")
        val pinned = pinnedList(account)
        if (pinned != null) {
            if (list.revision < pinned.list.revision) fail("rollback")
            if (list.revision == pinned.list.revision) {
                if (!pinned.list.bytes.contentEquals(listBytes)) fail("reused-revision")
                return@with pinned.list
            }
        }
        for (entry in list.devices) if (entry.status == "active" && isBurned(account, entry.device, entry.epoch)) fail("reactivation")
        putPinnedList(account, list, signature)
        for (entry in list.devices) if (entry.status == "revoked") burn(account, entry.device, entry.epoch)
        // Devices the account stopped listing lose authorization; their last known epoch is burned too.
        pinned?.list?.devices?.forEach { old -> if (list.devices.none { it.device == old.device }) burn(account, old.device, old.epoch) }
        list
    }

    /** Accepts a certificate only if the currently pinned list authorizes it; epochs and revisions never go backwards. */
    fun acceptCertificate(account: String, certBytes: ByteArray, signature: String): DeviceCertificate = store.transaction { acceptCertificateIn(this, account, certBytes, signature) }

    /** Participate in the caller's single native commit, rather than starting a nested transaction. */
    fun acceptCertificateIn(tx: DeviceRegistryTx, account: String, certBytes: ByteArray, signature: String): DeviceCertificate = with(tx) {
        if (!DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN, certBytes, signature, account)) fail("signature")
        val cert = DeviceIdentity.parseCertificate(certBytes)
        if (cert.server != server || cert.account != account) fail("scope")
        val pinned = pinnedList(account) ?: fail("no-list")
        DeviceIdentity.authorizeDevice(cert, pinned.list)
        certificate(account, cert.device)?.let { known ->
            if (cert.epoch < known.cert.epoch || (cert.epoch == known.cert.epoch && cert.revision < known.cert.revision)) fail("rollback")
        }
        putCertificate(account, cert, signature)
        cert
    }

    /** Convenience for a server bundle: list first, then the certificate under it. */
    fun acceptBundle(account: String, listBytes: ByteArray, listSignature: String, certBytes: ByteArray, certSignature: String): VerifiedPeerDevice {
        acceptList(account, listBytes, listSignature)
        val cert = acceptCertificate(account, certBytes, certSignature)
        return peerDevice(account, cert.device) ?: fail("stale-certificate")
    }

    /** The peer device as it stands now: null when unknown, revoked or no longer matching the pinned list. */
    fun peerDevice(account: String, device: String): VerifiedPeerDevice? = store.transaction { peerDeviceIn(this, account, device) }

    /** Participate in the caller's single native commit, rather than starting a nested transaction. */
    fun peerDeviceIn(tx: DeviceRegistryTx, account: String, device: String): VerifiedPeerDevice? = with(tx) {
        val pinned = pinnedList(account) ?: return@with null
        val known = certificate(account, device) ?: return@with null
        try { DeviceIdentity.authorizeDevice(known.cert, pinned.list) } catch (_: DeviceIdentityException) { return@with null }
        val c = known.cert
        VerifiedPeerDevice(account, device, c.epoch, c.signingKey, c.olmCurve25519?.let { DeviceIdentity.decodeKey(it) }, c)
    }
}

/** Staged in-memory store: a block that throws leaves nothing behind. */
internal class MemoryDeviceRegistryStore : DeviceRegistryStore {
    private val lists = HashMap<String, PinnedList>()
    private val burned = HashSet<String>()
    private val certs = HashMap<String, PinnedCertificate>()
    private val lock = Any()
    @Volatile var failNextCommit = false
    override fun <T> transaction(block: DeviceRegistryTx.() -> T): T = synchronized(lock) {
        val sl = HashMap<String, PinnedList>(); val sb = HashSet<String>(); val sc = HashMap<String, PinnedCertificate>()
        val tx = object : DeviceRegistryTx {
            override fun pinnedList(account: String) = sl[account] ?: lists[account]
            override fun putPinnedList(account: String, list: DeviceList, signature: String) { sl[account] = PinnedList(list, signature) }
            override fun isBurned(account: String, device: String, epoch: Long) = "$account|$device|$epoch".let { it in sb || it in burned }
            override fun burn(account: String, device: String, epoch: Long) { sb.add("$account|$device|$epoch") }
            override fun certificate(account: String, device: String) = sc["$account|$device"] ?: certs["$account|$device"]
            override fun putCertificate(account: String, cert: DeviceCertificate, signature: String) { sc["$account|${cert.device}"] = PinnedCertificate(cert, signature) }
        }
        val result = tx.block()
        if (failNextCommit) { failNextCommit = false; throw IllegalStateException("simulated commit failure") }
        lists.putAll(sl); burned.addAll(sb); certs.putAll(sc)
        result
    }
}
