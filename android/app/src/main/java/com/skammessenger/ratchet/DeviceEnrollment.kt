package com.skammessenger.ratchet

import com.skammessenger.SodiumRuntime
import com.goterl.lazysodium.interfaces.Sign
import java.security.SecureRandom

/**
 * Registration of this device for DM v2 and replenishment of its one-time keys
 * (docs/security/DM-V2-DEVICE-ENROLLMENT-AND-PREKEYS-2026-10-01.md §1-§2, package 3).
 * Rules the class enforces:
 *  - SLOT FIRST, THEN NETWORK: device id, epoch, device signing key, Olm account, certificate, device
 *  list and the enrollment record are committed in ONE slot transaction before the first request;
 *  every stage transition is its own transaction AFTER the server's reply.
 *  - A LOST REPLY NEVER REGENERATES ANYTHING: the same stored bytes are sent again (the server is
 *  idempotent for identical bytes); a prekey batch is recorded with its exact items and signatures
 *  before publication and republished from that record.
 *  - SEVERAL PHONES PER ACCOUNT: a LIST CONFLICT (`Device list rollback` /
 *  `Device list revision reused`, i.e. another phone of the account published first) is resolved from the
 *  account's own signed list: revision + 1, every other device kept exactly as listed (active stays active,
 *  revoked stays revoked), this device added as active, the certificate unchanged. An old or lost phone is
 *  removed only by an explicit [revokeDevice] from another phone; [ownDevices] shows the list.
 *  - A REVOKED EPOCH (`Revoked device epoch cannot be reactivated`, `Device epoch requires re-enrollment`)
 *  stops the enrollment with a visible error; a new registration is an explicit user action with a
 *  NEW device id ([reset]).
 *  - ONE PUBLISHER PER SLOT: all network-facing work shares the store publication monitor across engines/views.
 * Signing material: the device Ed25519 key is generated here and lives only in the slot; the account
 * key signs certificate and list through [AccountSigner] (CryptoPlugin in the app, a test key in tests).
 */
internal class EnrollmentRecord(
    val stage: String, val deviceId: String, val epoch: Long,
    val deviceSigningSecret: ByteArray, val deviceSigningKey: String,
    val certBytes: ByteArray, val certSig: String, val certSha256: String,
    val listBytes: ByteArray, val listSig: String, val listRevision: Long,
    val error: String? = null,
) {
    fun detached() = EnrollmentRecord(stage,deviceId,epoch,deviceSigningSecret.copyOf(),deviceSigningKey,
        certBytes.copyOf(),certSig,certSha256,listBytes.copyOf(),listSig,listRevision,error)
    fun copyWith(stage: String = this.stage, listBytes: ByteArray = this.listBytes, listSig: String = this.listSig, listRevision: Long = this.listRevision, error: String? = this.error) =
        EnrollmentRecord(stage, deviceId, epoch, deviceSigningSecret, deviceSigningKey, certBytes, certSig, certSha256, listBytes, listSig, listRevision, error)
}
internal class PrekeyBatchItem(val id: String, val curve25519: String, val sig: String)
/** One publication, recorded with the new account pickle before the request; republished verbatim until the server answers. */
internal class PrekeyBatchRecord(val generation: Long, val epoch: Long, val oneTime: List<PrekeyBatchItem>, val fallback: PrekeyBatchItem?, val createdAt: Long)

internal interface EnrollmentTx {
    fun enrollment(): EnrollmentRecord?
    fun putEnrollment(record: EnrollmentRecord)
    /** The batch awaiting the server's reply, if any (at most one per slot). */
    fun pendingPrekeyBatch(): PrekeyBatchRecord?
    fun putPendingPrekeyBatch(record: PrekeyBatchRecord?)
    /** The account's own list this slot has learned and pinned (verified), if any; stores without a registry know none. */
    fun learnedOwnList(account: String): PinnedList? = null
}

/** Registration only needs Olm and enrollment state; no Megolm implementation is required. */
internal interface EnrollmentStateTx : RatchetTx, EnrollmentTx
internal interface EnrollmentStore {
    /** Shared by every enrollment view/engine of the same store, separate from native SQLite. */
    val publicationMonitor:Any get()=this
    fun <T> transaction(block: EnrollmentStateTx.() -> T): T
}
internal fun VaultStore.enrollmentView(): EnrollmentStore = object : EnrollmentStore {
    override val publicationMonitor:Any get()=this@enrollmentView
    override fun <T> transaction(block: EnrollmentStateTx.() -> T): T = this@enrollmentView.transaction { block() }
}

/** Staged in-memory enrollment state: a block that throws leaves nothing behind. */
internal class EnrollmentStaging {
    var record: EnrollmentRecord? = null
    var batch: PrekeyBatchRecord? = null
    inner class Tx : EnrollmentTx {
        private var stagedRecord: EnrollmentRecord? = null; private var recordStaged = false
        private var stagedBatch: PrekeyBatchRecord? = null; private var batchStaged = false
        override fun enrollment() = (if (recordStaged) stagedRecord else record)?.detached()
        override fun putEnrollment(record: EnrollmentRecord) { stagedRecord = record.detached(); recordStaged = true }
        override fun pendingPrekeyBatch() = if (batchStaged) stagedBatch else batch
        override fun putPendingPrekeyBatch(record: PrekeyBatchRecord?) { stagedBatch = record; batchStaged = true }
        fun commit() { if (recordStaged) record = stagedRecord; if (batchStaged) batch = stagedBatch }
    }
}

/** Account-key signatures over domain-separated bytes (base64url detached signature). */
internal interface AccountSigner {
    val account: String
    fun sign(domain: String, bytes: ByteArray): String
}

/** The server said no: the outcome is known and a retry with the same bytes would be refused again. */
internal class DmV2Refusal(message: String) : RuntimeException(message)
/** No usable reply (disconnect, timeout): the outcome is unknown and the same bytes must be sent again later. */
internal class DmV2TransportFailure(message: String) : RuntimeException(message)
/** Enrollment stopped by policy; [code] is one of `revoked`, `list`, `capacity`. */
internal class EnrollmentException(val code: String, message: String) : RuntimeException(message)

internal class PrekeyCounters(val oneTimeKeys: Long, val consumedRetained: Long, val fallbackKeyId: String?)
/** One certificate row of the account's own devices as the server stores it (exact bytes, verified by the caller). */
internal class OwnDeviceRecord(val device: String, val epoch: Long, val status: String, val certText: String, val certSig: String)
internal class OwnDeviceList(val revision: Long, val listText: String, val listSig: String, val devices: List<OwnDeviceRecord> = emptyList())
/** A phone of this account, from the verified own list: what "Your devices" shows. Dates come from its verified certificate. */
internal class OwnDevice(val device: String, val epoch: Long, val active: Boolean, val issued: java.time.Instant?, val expires: java.time.Instant?, val thisDevice: Boolean)

/** The four DM v2 operations enrollment needs; implemented over NetPlugin in the app and by a fake in tests. */
internal interface DmV2Transport {
    fun publishDevice(certText: String, certSig: String, listText: String, listSig: String): Long
    fun publishPrekeys(device: String, epoch: Long, keys: List<PrekeyBatchItem>, fallback: PrekeyBatchItem?): PrekeyCounters
    fun prekeyCount(device: String, epoch: Long): PrekeyCounters
    /** null when the account has published no list yet. */
    fun ownDeviceList(): OwnDeviceList?
    /** Bounded authorization-only lookup; trusted backends may reuse their own-list fixture. */
    fun ownAuthorizationList(): OwnDeviceList? = ownDeviceList()
}

internal class DeviceEnrollment(
    private val store: EnrollmentStore,
    private val engine: DmSessionEngine,
    private val signer: AccountSigner,
    private val transport: DmV2Transport,
    private val server: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(store: VaultStore, engine: DmSessionEngine, signer: AccountSigner, transport: DmV2Transport,
        server: String, now: () -> Long = System::currentTimeMillis) : this(store.enrollmentView(), engine, signer, transport, server, now)

    companion object {
        const val STAGE_CREATED = "created"
        const val STAGE_DEVICE_PUBLISHED = "device-published"
        const val STAGE_KEYS_PUBLISHED = "keys-published"
        const val STAGE_REVOKED = "revoked"
        const val TARGET_KEYS = 50
        const val LOW_WATER = 20
        const val CERTIFICATE_DAYS = 365L
        val CAPABILITIES = listOf("olm-v1", "storage-ack-v1")
        private const val B64 = android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        private val sodium by lazy { SodiumRuntime.instance }
        private fun b64(b: ByteArray): String = android.util.Base64.encodeToString(b, B64)
        private fun isListConflict(message: String) = message == "Device list rollback" || message == "Device list revision reused"
        // "not registered or not active" after this device was published means another phone revoked or delisted it.
        private fun isRevocation(message: String) = message == "Revoked device epoch cannot be reactivated" || message == "Device epoch requires re-enrollment" ||
            message == "Device is not registered or not active"
        const val LIST_ATTEMPTS = 3
    }

    private val lock = store.publicationMonitor

    /** The current record, or null before the first [ensure]. */
    fun record(): EnrollmentRecord? = store.transaction { enrollment() }
    fun isEnrolled(): Boolean {
        val rec=record() ?: return false
        return try { rec.stage==STAGE_KEYS_PUBLISHED } finally { rec.deviceSigningSecret.fill(0) }
    }

    /** Detached device-key signature under [domain] over exact bytes (envelopes, storage ACKs, group objects). */
    fun deviceSign(domain: String, bytes: ByteArray): String {
        val rec = record() ?: throw IllegalStateException("not enrolled")
        val m = DmV2Wire.signedInput(domain, bytes); val sig = ByteArray(Sign.BYTES)
        try {
            check(sodium.cryptoSignDetached(sig, m, m.size.toLong(), rec.deviceSigningSecret)) { "device signature" }
            return b64(sig)
        } finally { rec.deviceSigningSecret.fill(0);m.fill(0);sig.fill(0) }
    }

    /**
     * Drives the registration to `keys-published`, resuming from whatever stage the slot holds.
     * Throws [DmV2TransportFailure] when the outcome of a request is unknown (call again later: the same
     * bytes go out), [EnrollmentException] when policy stops it, [DmV2Refusal] for any other refusal.
     */
    fun ensure(): EnrollmentRecord = synchronized(lock) {
        var owned:EnrollmentRecord?=null
        try {
            // Capture inside the block: a post-read transaction failure must also wipe the copy.
            var rec = store.transaction { enrollment().also { owned=it } } ?: createMaterials().also { owned=it }
            if (rec.stage == STAGE_REVOKED) throw EnrollmentException("revoked", rec.error ?: "device revoked")
            if (rec.stage == STAGE_CREATED) rec = publishDevice(rec)
            if (rec.stage == STAGE_DEVICE_PUBLISHED) rec = publishInitialKeys(rec)
            rec // Success transfers this detached buffer to the caller.
        } catch(error:Throwable) { owned?.deviceSigningSecret?.fill(0);throw error }
    }

    /**
     * Explicit re-registration after a revocation (user action): a NEW device id, epoch 1, a NEW Olm account
     * (fresh identity keys, so the revoked identity is not re-published under another device id) and fresh
     * materials, in one transaction. Olm sessions opened under the old identity are left to the caller's
     * higher-level reset; peers re-key against the new certificate anyway.
     */
    fun reset() = synchronized(lock) {
        store.transaction { engine.resetAccountIn(this); createMaterialsIn(this) }
    }

    /** Asks the server for this device's counters and tops the one-time keys up if they are low (never twice for one shortfall). */
    fun checkKeys(): PrekeyCounters = synchronized(lock) {
        val rec = requireEnrolled()
        try {
            republishPending(rec)
            val counters = try { transport.prekeyCount(rec.deviceId, rec.epoch) } catch (e: DmV2Refusal) { stopIfRevoked(rec, e); throw e }
            // Native transports validate before return; preserve the same guard for injected backends.
            if(counters.oneTimeKeys !in 0..100 || counters.consumedRetained !in 0..9007199254740991L ||
                (counters.fallbackKeyId!=null && !Regex("[A-Za-z0-9+/_-]{1,32}").matches(counters.fallbackKeyId)))
                throw EnrollmentException("list","invalid prekey counters")
            replenishFrom(rec, counters)
        } finally { rec.deviceSigningSecret.fill(0) }
    }

    /**
     * "Your devices": the account's phones from its own signed list, each certificate verified with the account key.
     * If the list shows THIS device revoked (another phone removed it), the slot is marked revoked here.
     */
    fun ownDevices(): List<OwnDevice> = synchronized(lock) {
        val rec = store.transaction { enrollment() } ?: throw IllegalStateException("not enrolled")
        // The record's copy of the device signing secret is wiped
        // when this read ends, as in checkKeys; nothing here signs.
        try { ownDevicesOf(rec) } finally { rec.deviceSigningSecret.fill(0) }
    }
    private fun ownDevicesOf(rec: EnrollmentRecord): List<OwnDevice> {
        val (own, list) = verifiedOwnList(0, knownOwnLists(rec)) ?: return emptyList()
        val certs = own.devices.associateBy { it.device }
        val result = list.devices.map { entry ->
            val cert = certs[entry.device]?.let { r ->
                val bytes = r.certText.toByteArray(Charsets.UTF_8)
                if (!DeviceIdentity.verify(DmV2Wire.DEVICE_DOMAIN, bytes, r.certSig, signer.account)) null
                else try { DeviceIdentity.parseCertificate(bytes).takeIf { it.account == signer.account && it.server == server && it.device == entry.device && it.sha256 == entry.certSha256 } } catch (_: DeviceIdentityException) { null }
            }
            OwnDevice(entry.device, entry.epoch, entry.status == "active", cert?.issued, cert?.expires, entry.device == rec.deviceId)
        }
        val mine = result.firstOrNull { it.thisDevice }
        if (rec.stage == STAGE_KEYS_PUBLISHED && list.revision >= rec.listRevision && (mine == null || !mine.active)) {
            store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = "removed by another device")) }
        }
        return result
    }

    /**
     * Removes another phone of this account (an old install, a lost or sold phone): revision + 1 of the own list
     * with that device revoked, published together with this device's unchanged certificate. Idempotent: an
     * already revoked device is a no-op. This device cannot revoke itself here.
     */
    fun revokeDevice(device: String) = synchronized(lock) {
        // Every record read here carries a copy of the device signing secret (only the
        // account key signs the list); each copy is wiped, as in checkKeys - the one held when this ends, and each replaced one.
        val held = arrayOf(requireEnrolled())
        try { revokeDeviceWith(held, device) } finally { held[0].deviceSigningSecret.fill(0) }
    }
    private fun revokeDeviceWith(held: Array<EnrollmentRecord>, device: String) {
        if (device == held[0].deviceId) throw EnrollmentException("list", "this device cannot remove itself here")
        repeat(LIST_ATTEMPTS) {
            val rec = held[0]
            val (_, list) = verifiedOwnList(rec.listRevision, knownOwnLists(rec)) ?: throw EnrollmentException("list", "server holds no device list")
            val target = list.devices.firstOrNull { it.device == device } ?: throw EnrollmentException("list", "unknown device")
            if (target.status == "revoked") return
            if (list.devices.none { it.device == rec.deviceId && it.status == "active" }) {
                store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = "removed by another device")) }
                throw EnrollmentException("revoked", "this device was removed by another device")
            }
            val entries = list.devices.map { if (it.device == device) DeviceListEntry(it.device, it.epoch, it.revision, it.certSha256, "revoked") else it }
            val next = DeviceIdentityBuilder.deviceList(server, signer.account, list.revision + 1, DeviceIdentityBuilder.time(now()), entries)
            val nextSig = signer.sign(DmV2Wire.DEVICE_LIST_DOMAIN, next)
            try {
                transport.publishDevice(String(rec.certBytes, Charsets.UTF_8), rec.certSig, String(next, Charsets.UTF_8), nextSig)
                store.transaction { putEnrollment(rec.copyWith(listBytes = next, listSig = nextSig, listRevision = list.revision + 1)) }
                return
            } catch (e: DmV2Refusal) {
                stopIfRevoked(rec, e)
                if (!isListConflict(e.message ?: "")) throw e   // another phone changed the list meanwhile: read it again
                rec.deviceSigningSecret.fill(0)
                held[0] = requireEnrolled()
            }
        }
        throw EnrollmentException("list", "the device list keeps changing; try again")
    }

    private fun stopIfRevoked(rec: EnrollmentRecord, e: DmV2Refusal) {
        if (isRevocation(e.message ?: "")) {
            store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = e.message)) }
            throw EnrollmentException("revoked", e.message ?: "")
        }
    }

    /**
     * The account's own list from the server, signature and scope verified, not older than [minRevision]; null if none.
     * Security review 2026-10-14 (C1, C2): it must also hold against every list in [known] - never older, the same bytes at
     * the same revision, and no revoked device epoch active again. A server handing back an older list would otherwise hide
     * a phone added later from this screen, and the next removal signed here would quietly bring a removed phone back.
     */
    private fun verifiedOwnList(minRevision: Long, known: List<DeviceList>): Pair<OwnDeviceList, DeviceList>? {
        val own = transport.ownDeviceList() ?: return null
        val bytes = own.listText.toByteArray(Charsets.UTF_8)
        if (!DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN, bytes, own.listSig, signer.account)) throw EnrollmentException("list", "own device list signature mismatch")
        val list = DeviceIdentity.parseDeviceList(bytes)
        if (list.server != server || list.account != signer.account || list.revision != own.revision) throw EnrollmentException("list", "own device list scope mismatch")
        if (list.revision < minRevision) throw EnrollmentException("list", "server list older than the one we published")
        for (k in known) {
            if (list.revision < k.revision) throw EnrollmentException("list", "server list older than the one this phone knows")
            if (list.revision == k.revision && !list.bytes.contentEquals(k.bytes)) throw EnrollmentException("list", "server list differs from the one this phone knows")
            val revoked = k.devices.filter { it.status == "revoked" }.mapTo(HashSet()) { it.device to it.epoch }
            if (list.devices.any { it.status == "active" && (it.device to it.epoch) in revoked }) throw EnrollmentException("list", "server list shows a removed phone active again")
        }
        return own to list
    }

    /**
     * The own lists this phone stands behind: the one it last published (a first list or one rebuilt after a conflict is
     * not published yet, and a revoked slot signs nothing) and the newest one it learned and pinned.
     */
    /**
     * Review 2026-10-15 (point 25, M2): whether this phone's removal is proven by the account's own signed list, not only a plain
     * server refusal (stopIfRevoked, publishDevice, publishBatch record those too). Recorded from a signed list already, or the
     * server's own list now: signed by the account key, never older than what this phone published or learned, and this device
     * absent or revoked there. No list, a refusal or no network proves nothing (false).
     */
    fun revocationProven(): Boolean = synchronized(lock) {
        val rec = store.transaction { enrollment() } ?: return false
        try {
            if (rec.stage != STAGE_REVOKED) return false
            if (rec.error == "removed by another device") return true // Written only from a verified own list.
            val known = ArrayList<DeviceList>(2)
            known.add(DeviceIdentity.parseDeviceList(rec.listBytes))
            store.transaction { learnedOwnList(signer.account) }?.let { known.add(it.list) }
            val (_, list) = try { verifiedOwnList(rec.listRevision, known) } catch (_: EnrollmentException) { null } ?: return false
            val mine = list.devices.firstOrNull { it.device == rec.deviceId && it.epoch == rec.epoch }
            return mine == null || mine.status == "revoked"
        } finally { rec.deviceSigningSecret.fill(0) }
    }

    private fun knownOwnLists(rec: EnrollmentRecord): List<DeviceList> {
        val known = ArrayList<DeviceList>(2)
        if (rec.stage == STAGE_DEVICE_PUBLISHED || rec.stage == STAGE_KEYS_PUBLISHED) known.add(DeviceIdentity.parseDeviceList(rec.listBytes))
        store.transaction { learnedOwnList(signer.account) }?.let { known.add(it.list) }
        return known
    }

    /** The server's `dm_prekeys_low` notice: only acted upon for our own device and epoch, and only through the counters. */
    fun onLowWater(device: String, epoch: Long) {
        val rec = record() ?: return
        try { if (rec.stage == STAGE_KEYS_PUBLISHED && rec.deviceId == device && rec.epoch == epoch) checkKeys() }
        finally { rec.deviceSigningSecret.fill(0) }
    }

    /** Called after an incoming pre-key message (one of our keys was consumed) or on reconnect. */
    fun afterKeyConsumed() { if (isEnrolled()) checkKeys() }

    // ---- stage 0: materials ----
    private fun createMaterials(): EnrollmentRecord {
        var created:EnrollmentRecord?=null
        try { return store.transaction { createMaterialsIn(this).also { created=it } } }
        catch(error:Throwable) { created?.deviceSigningSecret?.fill(0);throw error }
    }
    private fun createMaterialsIn(tx: EnrollmentStateTx): EnrollmentRecord {
        val deviceId = b64(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val pk = ByteArray(Sign.PUBLICKEYBYTES); val sk = ByteArray(Sign.SECRETKEYBYTES)
        var handedOff=false
        try {
        check(sodium.cryptoSignKeypair(pk, sk)) { "device keypair" }
        val identity = engine.identityKeysIn(tx)
        val t = now()
        val cert = DeviceIdentityBuilder.certificate(server, signer.account, deviceId, 1, b64(pk), CAPABILITIES,
            b64(identity.ed25519), b64(identity.curve25519), DeviceIdentityBuilder.time(t), DeviceIdentityBuilder.time(t + CERTIFICATE_DAYS * 86400000L), 1)
        val certSha = DeviceIdentity.sha256Hex(cert)
        val list = DeviceIdentityBuilder.deviceList(server, signer.account, 1, DeviceIdentityBuilder.time(t), listOf(DeviceListEntry(deviceId, 1, 1, certSha, "active")))
        val rec = EnrollmentRecord(STAGE_CREATED, deviceId, 1, sk, b64(pk), cert, signer.sign(DmV2Wire.DEVICE_DOMAIN, cert), certSha,
            list, signer.sign(DmV2Wire.DEVICE_LIST_DOMAIN, list), 1)
        tx.putEnrollment(rec); tx.putPendingPrekeyBatch(null)
        handedOff=true;return rec
        } finally { pk.fill(0);if(!handedOff)sk.fill(0) }
    }

    // ---- stage 1: certificate + list ----
    private fun publishDevice(start: EnrollmentRecord): EnrollmentRecord {
        var rec = start
        var attempts = 0
        while (true) {
            try {
                transport.publishDevice(String(rec.certBytes, Charsets.UTF_8), rec.certSig, String(rec.listBytes, Charsets.UTF_8), rec.listSig)
                return store.transaction { rec.copyWith(stage = STAGE_DEVICE_PUBLISHED).also { putEnrollment(it) } }
            } catch (e: DmV2Refusal) {
                val why = e.message ?: ""
                if (isRevocation(why)) {
                    store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = why)) }
                    throw EnrollmentException("revoked", why)
                }
                if (isListConflict(why) && attempts++ < LIST_ATTEMPTS) { rec = rebuildListFromServer(rec); continue }
                throw e
            }
        }
    }

    /**
     * §1 recovery, several phones per account: our own signed list from the server, verified, then revision + 1 with
     * every other device kept exactly as listed and this device added (or replaced) as active.
     */
    private fun rebuildListFromServer(rec: EnrollmentRecord): EnrollmentRecord {
        val (_, list) = verifiedOwnList(rec.listRevision, knownOwnLists(rec)) ?: throw EnrollmentException("list", "server reports a list conflict but holds no list")
        list.devices.firstOrNull { it.device == rec.deviceId && it.status == "revoked" }?.let {
            store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = "removed by another device")) }
            throw EnrollmentException("revoked", "this device was removed by another device")
        }
        val entries = ArrayList<DeviceListEntry>()
        for (d in list.devices) if (d.device != rec.deviceId) entries.add(d)
        entries.add(DeviceListEntry(rec.deviceId, rec.epoch, 1, rec.certSha256, "active"))
        if (entries.size > DeviceIdentity.MAX_DEVICES) throw EnrollmentException("list", "too many devices on this account; remove old ones from another phone")
        val rebuilt = DeviceIdentityBuilder.deviceList(server, signer.account, list.revision + 1, DeviceIdentityBuilder.time(now()), entries)
        return store.transaction { rec.copyWith(listBytes = rebuilt, listSig = signer.sign(DmV2Wire.DEVICE_LIST_DOMAIN, rebuilt), listRevision = list.revision + 1).also { putEnrollment(it) } }
    }

    // ---- stage 2: one-time keys ----
    private fun publishInitialKeys(rec: EnrollmentRecord): EnrollmentRecord {
        val pending = store.transaction { pendingPrekeyBatch() } ?: generateBatch(rec, TARGET_KEYS, withFallback = true)
        publishBatch(rec, pending)
        return store.transaction { rec.copyWith(stage = STAGE_KEYS_PUBLISHED).also { putEnrollment(it) } }
    }

    /** New keys and the batch record in ONE transaction with the advanced account pickle. */
    private fun generateBatch(rec: EnrollmentRecord, count: Int, withFallback: Boolean): PrekeyBatchRecord = store.transaction {
        check(pendingPrekeyBatch() == null) { "a batch is already pending" }
        val batch = try { engine.generateKeysIn(this, count, withFallback) } catch (e: RatchetException) {
            if (e.code == "capacity") throw EnrollmentException("capacity", "one-time key store is full; publish and consume before generating more") else throw e
        }
        fun item(k: DmSessionEngine.PublishedKey): PrekeyBatchItem {
            val curve = b64(k.curve25519)
            return PrekeyBatchItem(k.id, curve, b64(engine.signIn(this, DmV2Wire.prekeyInput(server, signer.account, rec.deviceId, rec.epoch, k.id, curve))))
        }
        val record = PrekeyBatchRecord(now(), rec.epoch, batch.oneTime.map { item(it) }, batch.fallback?.let { item(it) }, now())
        putPendingPrekeyBatch(record)
        record
    }

    /** Sends the recorded batch verbatim; on success marks the keys published and clears the record in one transaction. */
    private fun publishBatch(rec: EnrollmentRecord, batch: PrekeyBatchRecord): PrekeyCounters {
        val counters = try { transport.publishPrekeys(rec.deviceId, rec.epoch, batch.oneTime, batch.fallback) } catch (e: DmV2Refusal) {
            if (isRevocation(e.message ?: "")) { store.transaction { putEnrollment(rec.copyWith(stage = STAGE_REVOKED, error = e.message)) }; throw EnrollmentException("revoked", e.message ?: "") }
            throw e   // the record stays: an operator-visible error, never a silent regeneration
        }
        store.transaction {
            val current=enrollment() ?: throw EnrollmentException("list","publication source missing")
            try {
                if(current.deviceId!=rec.deviceId || current.epoch!=rec.epoch ||
                    current.certSha256!=rec.certSha256 || current.stage==STAGE_REVOKED)
                    throw EnrollmentException("list","publication source changed")
                val pending=pendingPrekeyBatch()
                if(pending!=null) {
                    if(!sameBatch(pending,batch))throw EnrollmentException("list","prekey publication superseded")
                    engine.markPublishedIn(this);putPendingPrekeyBatch(null)
                } // Already confirmed by another view: never mark unrelated newly generated keys.
            } finally { current.deviceSigningSecret.fill(0) }
        }
        return counters
    }

    private fun sameBatch(a:PrekeyBatchRecord,b:PrekeyBatchRecord):Boolean {
        fun item(x:PrekeyBatchItem?,y:PrekeyBatchItem?):Boolean =
            if(x==null || y==null)x==null && y==null else x.id==y.id && x.curve25519==y.curve25519 && x.sig==y.sig
        return a.generation==b.generation && a.epoch==b.epoch && a.createdAt==b.createdAt &&
            a.oneTime.size==b.oneTime.size && a.oneTime.indices.all { item(a.oneTime[it],b.oneTime[it]) } &&
            item(a.fallback,b.fallback)
    }

    private fun republishPending(rec: EnrollmentRecord): PrekeyCounters? {
        val pending = store.transaction { pendingPrekeyBatch() } ?: return null
        return publishBatch(rec, pending)
    }

    /** §2: target 50 / low water 20; one bounded batch per shortfall; fallback only when the server holds none. */
    private fun replenishFrom(rec: EnrollmentRecord, counters: PrekeyCounters): PrekeyCounters {
        val needFallback = counters.fallbackKeyId == null
        if (counters.oneTimeKeys >= LOW_WATER && !needFallback) return counters
        val count = (TARGET_KEYS - counters.oneTimeKeys).coerceIn(0, TARGET_KEYS.toLong()).toInt()
        if (count == 0 && !needFallback) return counters
        val batch = generateBatch(rec, count, needFallback)
        return publishBatch(rec, batch)
    }

    private fun requireEnrolled(): EnrollmentRecord {
        val rec = store.transaction { enrollment() } ?: throw IllegalStateException("not enrolled")
        if (rec.stage != STAGE_KEYS_PUBLISHED) {
            rec.deviceSigningSecret.fill(0)
            throw IllegalStateException("enrollment incomplete: " + rec.stage)
        }
        return rec
    }
}
