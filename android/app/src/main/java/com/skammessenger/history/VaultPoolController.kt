package com.skammessenger.history

import android.content.ContentValues

/** Always present, including before duress setup. No decoy reference or pool private key. */
internal class VaultPoolController(private val db: VaultDatabase, private val slots: VaultSlots,
    private val fault: (String) -> Unit) {
    private val crypto get() = slots.crypto
    private val keys get() = slots.keys
    private val sealed = SealedKillTokenPool(crypto)
    private class Control(val generation: ByteArray, val mode: Int, val digest: ByteArray)
    internal class Snapshot internal constructor(internal val alias: String, internal val capsule: ByteArray,
        internal val descriptor: ByteArray)

    init {
        when (db.sql.version) {
            1 -> provision()
            2 -> {
                demand(db.meta(INTENT) == null)
                val alias = alias()
                demand(keys.contains(alias), VaultError.UNAVAILABLE)
                demand(db.meta(CAPSULE)?.size == 256 && db.meta(DESCRIPTOR)?.size == 64)
            }
            else -> throw VaultException(VaultError.CORRUPT)
        }
    }
    companion object {
        internal const val ALIAS = "pool-controller-alias"
        internal const val INTENT = "pool-controller-intent"
        internal const val CAPSULE = "pool-controller-capsule"
        private const val DESCRIPTOR = "pool-descriptor"
    }
    private fun alias(): String {
        val raw = db.meta(ALIAS) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(raw.size == 64)
        return raw.toString(Charsets.US_ASCII).also { VaultFormat.id(it) }
    }
    private fun aad(alias: String) = VaultFormat.context("kill-pool-controller-v1", slots.install, alias.toByteArray(Charsets.US_ASCII))
    private fun writable() {
        demand(db.sql.inTransaction(), VaultError.INVALID)
        demand(keys.deviceUnlocked(), VaultError.LOCKED)
    }
    private fun capsule(alias: String, descriptor: ByteArray, mode: Int): ByteArray {
        val body = VaultFormat.pack { int(1); bytes(crypto.random(32)); int(mode); bytes(VaultFormat.digest(descriptor)) }
        val padded = try { crypto.padded(body, 228) } finally { body.fill(0) }
        return try { keys.wrap(alias, padded, aad(alias)).also { demand(it.size == 256) } }
        finally { padded.fill(0) }
    }
    private fun newDescriptor(): ByteArray {
        val (pk, sk) = crypto.boxKeys()
        return try { crypto.random(32) + pk } finally { pk.fill(0); sk.fill(0) }
    }
    /** Only schema 1 ever had unused random reservations; schema 2 cannot silently reprovision. */
    private fun provision() {
        demand(keys.deviceUnlocked(), VaultError.LOCKED)
        demand(db.meta(ALIAS) == null && db.meta(CAPSULE) == null)
        var raw = db.meta(INTENT)
        if (raw == null) {
            raw = crypto.randomId().toByteArray(Charsets.US_ASCII)
            db.tx { db.meta(INTENT, raw); fault("pool-controller-intent") }
        }
        demand(raw.size == 64)
        val name = raw.toString(Charsets.US_ASCII).also { VaultFormat.id(it) }
        fault("pool-controller-intent-committed")
        if (!keys.contains(name)) keys.create(name, VaultKeyRole.READ, slots.mode)
        fault("pool-controller-key-created")
        db.tx {
            writable()
            val descriptor = newDescriptor()
            db.meta(ALIAS, raw)
            db.meta(DESCRIPTOR, descriptor)
            db.meta(CAPSULE, capsule(name, descriptor, 0))
            resetCells(descriptor)
            db.sql.version = 2
            db.sql.delete("meta", "name=?", arrayOf(INTENT))
            fault("pool-controller-before-commit")
        }
        fault("pool-controller-committed")
    }
    private fun read(): Pair<Snapshot, Control> {
        demand(db.sql.version == 2 && db.meta(INTENT) == null)
        demand(keys.deviceUnlocked(), VaultError.LOCKED)
        val alias = alias(); demand(keys.contains(alias), VaultError.UNAVAILABLE)
        val box = db.meta(CAPSULE) ?: throw VaultException(VaultError.UNAVAILABLE)
        val descriptor = db.meta(DESCRIPTOR) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(box.size == 256 && descriptor.size == 64)
        val padded = try { keys.unwrap(alias, box, aad(alias)) }
        catch (e: VaultException) { throw e }
        catch (_: Exception) { throw VaultException(if (keys.deviceUnlocked()) VaultError.CORRUPT else VaultError.LOCKED) }
        val raw = try { crypto.unpad(padded, 224) } finally { padded.fill(0) }
        try {
            val d = VaultFormat.Decoder(raw); demand(d.int() == 1)
            val generation = d.bytes(32); val mode = d.int(); val digest = d.bytes(32); d.end()
            demand(generation.size == 32 && mode in 0..1 && digest.size == 32)
            demand(VaultFormat.equal(digest, VaultFormat.digest(descriptor)))
            return Snapshot(alias, box, descriptor) to Control(generation, mode, digest)
        } finally { raw.fill(0) }
    }
    private fun resetCells(descriptor: ByteArray) {
        writable()
        val positions = slots.positions()
        demand(positions.size == VaultFormat.SLOTS && positions.map { it.index } == (0 until VaultFormat.SLOTS).toList())
        KillPoolPair.take(null, null).use { empty -> positions.forEach { writeCell(it, descriptor, empty) } }
    }
    private fun writeCell(slot: SlotPosition, descriptor: ByteArray, pair: KillPoolPair, erase: Boolean = false) {
        val context = KillPoolContext(slots.install, descriptor, slot.index, slot.generation)
        val entry = sealed.seal(context, pair, erase)
        try {
            demand(db.sql.update("pool", ContentValues().apply { put("box", entry) },
                "position=?", arrayOf(slot.index.toString())) == 1)
        } finally { entry.fill(0) }
    }
    /** Native store serializes callers; the caller must still recheck its session before FULL commit. */
    fun prepare(newCandidate: Boolean): Snapshot {
        writable()
        val (snapshot, control) = read()
        if (!newCandidate || control.mode == 1) return snapshot
        val descriptor = newDescriptor()
        val box = capsule(snapshot.alias, descriptor, 0)
        db.meta(DESCRIPTOR, descriptor); db.meta(CAPSULE, box); resetCells(descriptor)
        return Snapshot(snapshot.alias, box, descriptor)
    }
    /** No account is left on the phone (a visible account's deletion took the rest) - the pool goes back
     * to a new phone's: unconfigured (mode 0), a new descriptor, empty cells. Only with no position READY; in a transaction. */
    internal fun resetEmpty() {
        writable()
        demand(slots.positions().none { it.state == VaultSlots.READY }, VaultError.CONFLICT)
        val (snapshot, _) = read()
        val descriptor = newDescriptor()
        val box = capsule(snapshot.alias, descriptor, 0)
        db.meta(DESCRIPTOR, descriptor); db.meta(CAPSULE, box); resetCells(descriptor)
    }
    /** Initial setup only. A later reset requires its own authenticated old-code transition. */
    internal fun configureInitial(writeHeader:(Snapshot,ByteArray)->Unit):Snapshot {
        writable()
        val (previous,control)=read();demand(control.mode==0,VaultError.CONFLICT)
        val (pk,sk)=crypto.boxKeys()
        try {
            val descriptor=crypto.random(32)+pk
            val box=capsule(previous.alias,descriptor,1)
            db.meta(DESCRIPTOR,descriptor);db.meta(CAPSULE,box);resetCells(descriptor)
            val snapshot=Snapshot(previous.alias,box,descriptor)
            writeHeader(snapshot,sk);recheck(snapshot)
            return snapshot
        } finally { pk.fill(0);sk.fill(0) }
    }
    internal fun configured(descriptor:ByteArray):Snapshot {
        writable();val (snapshot,control)=read()
        demand(control.mode==1 && VaultFormat.equal(snapshot.descriptor,descriptor),VaultError.STALE)
        return snapshot
    }
    /** Authenticated disable only, in the transaction that stages the duress header erasure. Private key is discarded. */
    internal fun disable(previous:Snapshot):Snapshot {
        recheck(previous);val (snapshot,control)=read()
        demand(control.mode==1 && VaultFormat.equal(snapshot.descriptor,previous.descriptor),VaultError.STALE)
        val descriptor=newDescriptor()
        val box=capsule(snapshot.alias,descriptor,0)
        db.meta(DESCRIPTOR,descriptor);db.meta(CAPSULE,box);resetCells(descriptor)
        return Snapshot(snapshot.alias,box,descriptor)
    }
    /** Already-disabled retry check. A configured pool (including a later re-enable) answers LOCKED. */
    internal fun unconfigured():Snapshot {
        writable();val (snapshot,control)=read()
        demand(control.mode==0,VaultError.LOCKED)
        return snapshot
    }
    fun recheck(snapshot: Snapshot) {
        writable()
        demand(keys.contains(snapshot.alias), VaultError.UNAVAILABLE)
        demand(alias() == snapshot.alias && db.meta(CAPSULE)?.let { VaultFormat.equal(it, snapshot.capsule) } == true &&
            db.meta(DESCRIPTOR)?.let { VaultFormat.equal(it, snapshot.descriptor) } == true, VaultError.STALE)
    }
    /** [erase]: This account is hidden (the duress code erases it). */
    fun write(slot: SlotPosition, pair: KillPoolPair, snapshot: Snapshot, erase: Boolean = false) {
        recheck(snapshot)
        val current = slots.position(slot.index)
        demand(current.state == VaultSlots.READY && VaultFormat.equal(current.generation, slot.generation), VaultError.STALE)
        writeCell(current, snapshot.descriptor, pair, erase)
        recheck(snapshot)
    }
    /** Authenticated journal binds this digest to the actual sealed row, not just a remembered descriptor. */
    fun publication(slot:SlotPosition,request:ByteArray,snapshot:Snapshot):ByteArray {
        recheck(snapshot);demand(request.size in 1..1024,VaultError.INVALID)
        val current=slots.position(slot.index)
        demand(current.state==VaultSlots.READY && VaultFormat.equal(current.generation,slot.generation),VaultError.STALE)
        val entry=db.sql.rawQuery("SELECT box FROM pool WHERE position=?",arrayOf(slot.index.toString())).use { c ->
            demand(c.moveToFirst());c.getBlob(0).also { demand(it.size==VaultFormat.POOL_ENTRY_BYTES && !c.moveToNext()) }
        }
        return VaultFormat.digest(VaultFormat.context("kill-token-publication-v1",slots.install,VaultFormat.int(slot.index),
            slot.generation,snapshot.descriptor,VaultFormat.digest(snapshot.capsule),VaultFormat.digest(request),VaultFormat.digest(entry)))
            .also { recheck(snapshot) }
    }
    /** Whether [slot]'s cell - sealed by its own account at its last opening under the configured
     * [descriptor] - asks to be erased. An empty, unreadable or older cell answers false: never erase what is not known. */
    internal fun erasesOnDuress(slot: SlotPosition, descriptor: ByteArray, secret: ByteArray): Boolean {
        val entry = db.sql.rawQuery("SELECT box FROM pool WHERE position=?", arrayOf(slot.index.toString())).use { c ->
            if (!c.moveToFirst()) return false
            c.getBlob(0)
        }
        return try {
            entry.size == VaultFormat.POOL_ENTRY_BYTES &&
                sealed.erases(KillPoolContext(slots.install, descriptor, slot.index, slot.generation), entry, secret)
        } catch (_: Exception) { false } finally { entry.fill(0) }
    }
    /** [slot]'s deletion request from its cell (its active and pending tokens), or null. */
    internal fun redemption(slot: SlotPosition, descriptor: ByteArray, secret: ByteArray): KillTokenRedemption? {
        val entry = db.sql.rawQuery("SELECT box FROM pool WHERE position=?", arrayOf(slot.index.toString())).use { c ->
            if (!c.moveToFirst()) return null
            c.getBlob(0)
        }
        return try {
            sealed.open(KillPoolContext(slots.install, descriptor, slot.index, slot.generation), entry, secret).use { pair ->
                KillTokenRedemption.of(listOfNotNull(pair.candidate(0), pair.candidate(1)))
            }
        } catch (_: Exception) { null } finally { entry.fill(0) }
    }
    /** Creation/erasure never asks whether this is a decoy. Configured pools retain every other cell. */
    fun slotChanged(slot: SlotPosition) {
        val snapshot = prepare(true)
        KillPoolPair.take(null, null).use { writeCell(slot, snapshot.descriptor, it) }
        recheck(snapshot)
    }
}
