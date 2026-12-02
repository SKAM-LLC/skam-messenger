package com.skammessenger.history

import java.util.Collections

internal data class DmFanoutSnapshot(val account: String, val revision: Long, val listDigest: String)
internal data class DmFanoutTarget(val account: String, val device: String, val epoch: Long,
                                  val olmCurve: String, val envelopeId: String)

/** Metadata only: no plaintext body, secret keys, authentication or storage semantics.
 * Lists are read-only at this API; direct constructors/copy callers must not mutate their inputs.
 * The codec takes bounded defensive copies and returns unmodifiable decoded lists.
 * The owner must check account/server scope, current sender and snapshot freshness separately:
 * this manifest deliberately has no fromAccount and cannot establish those facts.
 */
/** Storage and queue key of this fanout unit (see [DmFanoutCodec.key]). */
internal val DmFanoutManifest.key: String get() = DmFanoutCodec.key(logicalId, revision)

internal data class DmFanoutManifest(
    val fromDevice: String,
    val fromEpoch: Long,
    val peer: String,
    val logicalId: String,
    val revision: Long,
    val bodyDigest: String,
    val preparedAt: Long,
    val snapshots: List<DmFanoutSnapshot>,
    val targets: List<DmFanoutTarget>
)

/** Version 1 is the declaration-order fields, with signed big-endian numeric fields and
 * length-prefixed UTF-8 text, then snapshot and target counts followed by their records.
 * Canonical ordering is validated, never repaired by sorting or deduplication.
 */
internal object DmFanoutCodec {
    const val MAX_BYTES = 32768
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private val ACCOUNT_KEY = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val DIGEST = Regex("[0-9a-f]{64}")

    private fun stable(value: DmFanoutManifest): DmFanoutManifest {
        demand(value.snapshots.size in 1..2 && value.targets.size in 1..63, VaultError.INVALID)
        return value.copy(
            snapshots = Collections.unmodifiableList(ArrayList(value.snapshots)),
            targets = Collections.unmodifiableList(ArrayList(value.targets))
        )
    }

    fun validate(value: DmFanoutManifest) { validateStable(stable(value)) }

    /** The storage acknowledgement's revision bound (inner content format 2). */
    const val MAX_REVISION = 1_000_000_000L

    /** The fanout unit's storage and queue key: the message logicalId at revision 0 (existing data unchanged),
     * otherwise an ID derived from (logicalId, revision), so an edit or a tombstone of the same message is its own
     * fanout. The manifest keeps the message logicalId and revision, which the recipients acknowledge. */
    fun key(logicalId: String, revision: Long): String {
        demand(ID.matches(logicalId) && revision in 0..MAX_REVISION, VaultError.INVALID)
        if (revision == 0L) return logicalId
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("SKAM-dm-fanout-revision-v1\n$logicalId\n$revision".toByteArray(Charsets.UTF_8))
        return com.skammessenger.ratchet.DmV2Wire.base64Url(digest.copyOf(16))
    }

    private fun validateStable(value: DmFanoutManifest) {
        demand(ID.matches(value.fromDevice) && value.fromEpoch in 1..SAFE &&
            ACCOUNT_KEY.matches(value.peer) && ID.matches(value.logicalId) && value.revision in 0..MAX_REVISION &&
            DIGEST.matches(value.bodyDigest) && value.preparedAt in 0..SAFE, VaultError.INVALID)
        demand(value.snapshots.size in 1..2 && value.targets.size in 1..63, VaultError.INVALID)
        val accounts = HashSet<String>()
        var previousAccount: String? = null
        for (snapshot in value.snapshots) {
            demand(ACCOUNT_KEY.matches(snapshot.account) && snapshot.revision in 1..SAFE &&
                DIGEST.matches(snapshot.listDigest), VaultError.INVALID)
            demand(previousAccount?.let { it < snapshot.account } ?: true, VaultError.INVALID)
            demand(accounts.add(snapshot.account), VaultError.INVALID)
            previousAccount = snapshot.account
        }
        demand(value.peer in accounts, VaultError.INVALID)
        val envelopes = HashSet<String>()
        var previousTarget: DmFanoutTarget? = null
        for (target in value.targets) {
            demand(ACCOUNT_KEY.matches(target.account) && ID.matches(target.device) &&
                target.epoch in 1..SAFE && ACCOUNT_KEY.matches(target.olmCurve) &&
                ID.matches(target.envelopeId) && target.account in accounts, VaultError.INVALID)
            demand(previousTarget?.let {
                it.account < target.account || (it.account == target.account && it.device < target.device)
            } ?: true, VaultError.INVALID)
            demand(envelopes.add(target.envelopeId), VaultError.INVALID)
            previousTarget = target
        }
    }

    fun encode(value: DmFanoutManifest): ByteArray {
        val owned = stable(value)
        validateStable(owned)
        val raw = VaultFormat.pack {
            int(VERSION)
            text(owned.fromDevice); long(owned.fromEpoch); text(owned.peer); text(owned.logicalId)
            long(owned.revision); text(owned.bodyDigest); long(owned.preparedAt)
            int(owned.snapshots.size)
            for (snapshot in owned.snapshots) {
                text(snapshot.account); long(snapshot.revision); text(snapshot.listDigest)
            }
            int(owned.targets.size)
            for (target in owned.targets) {
                text(target.account); text(target.device); long(target.epoch)
                text(target.olmCurve); text(target.envelopeId)
            }
        }
        if (raw.size !in 1..MAX_BYTES) {
            raw.fill(0)
            throw VaultException(VaultError.INVALID)
        }
        return raw
    }

    fun decode(raw: ByteArray): DmFanoutManifest {
        // Reject the outer bound before wrapping/parsing the input or allocating record lists.
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val fromDevice = d.text(22)
        val fromEpoch = d.long()
        val peer = d.text(43)
        val logicalId = d.text(22)
        val revision = d.long()
        val bodyDigest = d.text(64)
        val preparedAt = d.long()
        val snapshotCount = d.int()
        demand(snapshotCount in 1..2)
        val snapshots = ArrayList<DmFanoutSnapshot>(snapshotCount)
        repeat(snapshotCount) { snapshots.add(DmFanoutSnapshot(d.text(43), d.long(), d.text(64))) }
        val targetCount = d.int()
        demand(targetCount in 1..63)
        val targets = ArrayList<DmFanoutTarget>(targetCount)
        repeat(targetCount) {
            targets.add(DmFanoutTarget(d.text(43), d.text(22), d.long(), d.text(43), d.text(22)))
        }
        d.end()
        val value = DmFanoutManifest(fromDevice, fromEpoch, peer, logicalId, revision, bodyDigest,
            preparedAt, Collections.unmodifiableList(snapshots), Collections.unmodifiableList(targets))
        try { validateStable(value) }
        catch (e: VaultException) {
            if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT)
            throw e
        }
        return value
    }
}
