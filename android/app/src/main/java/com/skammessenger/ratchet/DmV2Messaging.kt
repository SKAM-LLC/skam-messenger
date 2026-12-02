package com.skammessenger.ratchet

/**
 * The message half of DM v2 on the client: the server operations (get_dm_bundle, get_dm_sender_identity, send_dm_v2,
 * fetch_dm_v2, ack_dm_v2) and the checks that must pass before anything reaches [DmSessionEngine].
 * Order on receipt and on bundle use is always: signature over exact bytes, strict parse, scope,
 * authorization by the pinned device list. Nothing here stores history or decides the protocol of
 * a chat; that is the caller's job (docs/security/DM-V2-CANARY-PLAN-2026-10-01.md).
 */

/** One device of a peer as get_dm_bundle returned it: exact certificate text and at most one key. */
internal class RawBundleDevice(val device: String, val epoch: Long, val certText: String, val certSig: String, val oneTimeKey: RawOneTimeKey?)
internal class RawOneTimeKey(val id: String, val curve25519: String, val sig: String, val fallback: Boolean)
internal class RawPeerBundle(val account: String, val listText: String, val listSig: String, val devices: List<RawBundleDevice>)
internal class RawSenderIdentity(val msgId: Long, val account: String, val device: String, val epoch: Long, val listText: String, val listSig: String, val certText: String, val certSig: String)
internal class SentReceipt(val msgId: Long, val ts: Long, val duplicate: Boolean)
/** The server's authenticated route mark (§7а): such an envelope is a group control, never a chat message. */
internal class EnvelopePurpose(val kind: String, val group: Long, val roster: Long)
internal class IncomingEnvelope(val msgId: Long, val envelopeText: String, val sig: String, val ts: Long, val purpose: EnvelopePurpose?)

/** Message operations; implemented over NetPlugin ([NetDmV2Transport]) and by fakes in tests. */
internal interface DmV2MessageTransport {
    /** Consumes one one-time key per returned device on the server; [device] narrows it to one device. */
    fun bundle(account: String, device: String? = null): RawPeerBundle
    /** Read-only identity for a queued incoming message on our current device. */
    fun senderIdentity(device: String, epoch: Long, msgId: Long): RawSenderIdentity
    fun send(device: String, epoch: Long, envelopeText: String, sig: String): SentReceipt
    /** [send] that wakes no closed app of the recipient (a control no person waits for: a profile photo card); it is fetched
     * at the recipient's next fetch. */
    fun sendQuiet(device: String, epoch: Long, envelopeText: String, sig: String): SentReceipt = send(device, epoch, envelopeText, sig)
    /** [send] with the sealed notification preview for that device ([PushPreviewWire]); a server without previews ignores it. */
    fun sendWithPreview(device: String, epoch: Long, envelopeText: String, sig: String, preview: String): SentReceipt = send(device, epoch, envelopeText, sig)
    /** The preview keys [account]'s devices published (untrusted: the caller checks each against the device it verified), or
     * none: none published, a refusal, a server without previews, no connection. Never throws. */
    fun previewKeys(account: String): List<RawPreviewKey> = emptyList()
    /** [previewKeys] of several accounts in one read (a group message's members); an account left out has none. Never throws. */
    fun previewKeysFor(accounts: List<String>): Map<String, List<RawPreviewKey>> = emptyMap()
    fun fetch(device: String, epoch: Long, after: Long, limit: Int = 100): List<IncomingEnvelope>
    /** [sender]'s queued envelopes only, in order. A server without the filter
     * answers the head of the whole queue - as good to receive. */
    fun fetchFrom(device: String, epoch: Long, sender: String, limit: Int = 100): List<IncomingEnvelope> = fetch(device, epoch, 0, limit)
    fun ack(device: String, epoch: Long, ackText: String, sig: String): Long
    /** Several storage acknowledgements in one request (S23 2026-11-20: one round trip each made a backlog of hundreds
     * crawl): per item its msgId, or the server's refusal text as [ack] would have thrown it. This default sends them one
     * by one; a transport that reaches ack_dm_v2_batch sends them together. A transport failure throws (none recorded). */
    fun ackBatch(device: String, epoch: Long, items: List<Pair<String, String>>): List<AckOutcome> =
        items.map { (text, sig) -> try { AckOutcome(ack(device, epoch, text, sig), null) } catch (r: DmV2Refusal) { AckOutcome(null, r.message ?: "") } }
    /** What waits on the server for this device ([QueueSummary]), or null where the server cannot say (older, or no line). */
    fun queueSummary(device: String, epoch: Long): QueueSummary? = null
}
/** What waits on the server for this device: per sender of direct
 * chats its [count], newest [last] time and display [name]; per group its count and newest time. Routing facts only. */
internal class QueueSummary(val senders:Map<String,QueuedCount>,val names:Map<String,String>,val groups:Map<Long,QueuedCount>)
internal class QueuedCount(val count:Int,val last:Long)
/** One item of [DmV2MessageTransport.ackBatch]: [msgId] when recorded, else the server's [refusal]. */
internal class AckOutcome(val msgId: Long?, val refusal: String?)

/** A peer device ready for [DmSessionEngine.encrypt]: verified identity and, when the server had one, a verified key. */
internal class BundleDevice(val peer: VerifiedPeerDevice, val bundle: DmSessionEngine.PeerBundle?)

internal class DmV2BundleException(val code: String) : RuntimeException(code)

internal object DmV2Bundles {
    private const val SKEW_MS = 5 * 60_000L
    fun verifyIn(tx: DeviceRegistryTx, raw: RawPeerBundle, registry: DeviceRegistry, server: String,
                 now: Long = System.currentTimeMillis()): List<BundleDevice> {
        registry.acceptListIn(tx, raw.account, raw.listText.toByteArray(Charsets.UTF_8), raw.listSig)
        return raw.devices.mapNotNull { d ->
            val cert = registry.acceptCertificateIn(tx, raw.account, d.certText.toByteArray(Charsets.UTF_8), d.certSig)
            if (cert.device != d.device || cert.epoch != d.epoch) throw DmV2BundleException("bundle-mismatch")
            val peer = registry.peerDeviceIn(tx, raw.account, cert.device) ?: return@mapNotNull null
            if ("olm-v1" !in cert.capabilities || cert.olmEd25519 == null || peer.olmCurve25519 == null) return@mapNotNull null
            if (cert.expires.toEpochMilli() < now - SKEW_MS || cert.issued.toEpochMilli() > now + SKEW_MS) return@mapNotNull null
            val key = d.oneTimeKey
            val bundle = if (key == null) null else {
                val input = try { DmV2Wire.prekeyInput(server, raw.account, cert.device, cert.epoch, key.id, key.curve25519) } catch (_: IllegalArgumentException) { null }
                if (input == null || !DeviceIdentity.verifyExact(input, key.sig, cert.olmEd25519)) null
                else DmSessionEngine.PeerBundle(peer.olmCurve25519, DeviceIdentity.decodeKey(key.curve25519))
            }
            BundleDevice(peer, bundle)
        }
    }


    /**
     * Pins the bundle's list and certificates in [registry] and verifies every one-time key with the
     * device's Olm identity Ed25519 key from its certificate. A device without `olm-v1`, with an expired
     * certificate or with a key that does not verify is left out (never a fallback to v1 on its behalf);
     * a list or certificate the registry refuses fails the whole bundle.
     */
    fun verify(raw: RawPeerBundle, registry: DeviceRegistry, server: String, now: Long = System.currentTimeMillis()): List<BundleDevice> {
        return registry.transaction { verifyIn(this, raw, registry, server, now) }
    }
}

/** An incoming envelope after the sender device's signature, the parse and the scope checks. */
internal class VerifiedEnvelope(val envelope: DmEnvelope, val sender: VerifiedPeerDevice, val purpose: EnvelopePurpose?, val msgId: Long, val ts: Long)

internal object DmV2Incoming {
    /**
     * [sender] is the device the registry currently authorizes for the envelope's claimed origin; the caller
     * looks it up by the claimed (account, device) and must not have one for an unknown or revoked device.
     * Throws [DeviceIdentityException] with a stable code: signature, scope, epoch, recipient.
     */
    fun verify(raw: IncomingEnvelope, sender: VerifiedPeerDevice, server: String, myAccount: String, myDevice: String, maxCiphertext: Int = 65536): VerifiedEnvelope {
        val bytes = raw.envelopeText.toByteArray(Charsets.UTF_8)
        if (!DeviceIdentity.verify(DmV2Wire.ENVELOPE_DOMAIN, bytes, raw.sig, sender.signingKey)) throw DeviceIdentityException("signature")
        val env = DeviceIdentity.parseEnvelope(bytes, maxCiphertext)
        if (env.server != server || env.fromAccount != sender.account || env.fromDevice != sender.device) throw DeviceIdentityException("scope")
        if (env.fromEpoch != sender.epoch) throw DeviceIdentityException("epoch")
        if (env.toAccount != myAccount || env.toDevice != myDevice) throw DeviceIdentityException("recipient")
        return VerifiedEnvelope(env, sender, raw.purpose, raw.msgId, raw.ts)
    }

    /** Verify and pin identity together with the message in the caller's crash-safe transaction.
     * A failure must roll back this transaction; no list/certificate from a rejected envelope is committed.
     */
    fun verifyWithIdentityIn(tx: DeviceRegistryTx, raw: IncomingEnvelope, identity: RawSenderIdentity, registry: DeviceRegistry,
                             server: String, myAccount: String, myDevice: String, now: Long = System.currentTimeMillis()): VerifiedEnvelope {
        val sender=senderIdentityIn(tx,raw,identity,registry,now)
        return verify(raw,sender,server,myAccount,myDevice)
    }
    /** Authenticate only the routing identity in the SAME caller transaction. This is NOT envelope
     * acceptance; the caller must still invoke verify and AEAD before using/storing any content.
     * Split so malformed server identity is never mislabelled as a poison sealed message.
     */
    fun senderIdentityIn(tx:DeviceRegistryTx,raw:IncomingEnvelope,identity:RawSenderIdentity,
                         registry:DeviceRegistry,now:Long=System.currentTimeMillis()):VerifiedPeerDevice {
        if (raw.msgId <= 0 || raw.msgId > 9007199254740991L || identity.msgId != raw.msgId) throw DeviceIdentityException("message")
        registry.acceptListIn(tx, identity.account, identity.listText.toByteArray(Charsets.UTF_8), identity.listSig)
        val cert = registry.acceptCertificateIn(tx, identity.account, identity.certText.toByteArray(Charsets.UTF_8), identity.certSig)
        if (cert.device != identity.device || cert.epoch != identity.epoch) throw DeviceIdentityException("scope")
        if (cert.issued.toEpochMilli() > now + 300000L || cert.expires.toEpochMilli() < now - 300000L) throw DeviceIdentityException("time")
        if ("olm-v1" !in cert.capabilities || cert.olmEd25519 == null || cert.olmCurve25519 == null) throw DeviceIdentityException("capability")
        return registry.peerDeviceIn(tx, identity.account, identity.device) ?: throw DeviceIdentityException("stale-certificate")
    }

    /** [senderIdentityIn] for exactly the bytes this device already accepted for that sender device (S23 2026-11-20: their
     * two signature checks per received message were a large part of a backlog's time). Nothing is accepted again; the
     * pinned state decides as there: the certificate authorized by the pinned list, this device and epoch, in time, Olm. */
    fun pinnedSenderIn(tx:DeviceRegistryTx,raw:IncomingEnvelope,identity:RawSenderIdentity,
                       registry:DeviceRegistry,now:Long=System.currentTimeMillis()):VerifiedPeerDevice {
        if (raw.msgId <= 0 || raw.msgId > 9007199254740991L || identity.msgId != raw.msgId) throw DeviceIdentityException("message")
        val d = registry.peerDeviceIn(tx, identity.account, identity.device) ?: throw DeviceIdentityException("stale-certificate")
        val cert = d.cert
        val problem = when {
            cert.device != identity.device || cert.epoch != identity.epoch -> "scope"
            cert.issued.toEpochMilli() > now + 300000L || cert.expires.toEpochMilli() < now - 300000L -> "time"
            "olm-v1" !in cert.capabilities || cert.olmEd25519 == null || cert.olmCurve25519 == null -> "capability"
            else -> null
        }
        if (problem != null) { d.olmCurve25519?.fill(0); throw DeviceIdentityException(problem) }
        return d
    }

    /** The claimed origin, read before verification only to find the sender's pinned certificate. */
    fun claimedSender(raw: IncomingEnvelope): Pair<String, String>? = try {
        val o = org.json.JSONObject(raw.envelopeText).getJSONObject("from")
        o.getString("account") to o.getString("device")
    } catch (_: Exception) { null }

    /**
     * The storage acknowledgement for a committed envelope: digest of its exact bytes, the logical message
     * id and revision the receiver committed. [myEpoch] is the receiving device's epoch (the envelope names
     * only account and device). The caller signs it with the device key only AFTER the commit.
     */
    fun storageAck(v: VerifiedEnvelope, myEpoch: Long, logicalId: String, revision: Long, locked: Boolean, now: Long = System.currentTimeMillis()): ByteArray =
        DeviceIdentityBuilder.storageAck(v.envelope.server, v.envelope.toAccount, v.envelope.toDevice, myEpoch, v.envelope.fromAccount, v.envelope.fromDevice,
            v.envelope.envelopeId, logicalId, revision, DeviceIdentity.sha256Hex(v.envelope.bytes), if (locked) "stored-locked" else "stored", DeviceIdentityBuilder.time(now))
}
