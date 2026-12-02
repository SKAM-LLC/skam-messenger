package com.skammessenger.history

/** Source sections are exhaustive. An absent source is represented explicitly by zero chunks. */
internal enum class HistoryMigrationSource(val wire: Int) {
    MESSAGES(1), GROUP_KEYS(2), REACTIONS(3), REPLAY_KEY(4), REPLAY_JOURNAL(5),
    POT_EVENTS(6), MEDIA_OUTBOX(7), MEDIA_FILES(8), ACCOUNT_STATE(9);
    companion object {
        fun fromWire(wire: Int) = values().singleOrNull { it.wire == wire }
            ?: throw VaultException(VaultError.CORRUPT)
    }
}

internal data class MigrationSourceInventory(val source: HistoryMigrationSource, val chunks: Int,
    val bytes: Long, val digest: ByteArray)

internal data class HistoryMigrationInventory(val snapshot: String, val sources: List<MigrationSourceInventory>) {
    /** Copies/validates caller-owned lists and digests before entering a transaction. */
    fun frozen(): HistoryMigrationInventory = MigrationCodec.decodeInventory(MigrationCodec.inventory(this))
}

internal enum class HistoryMigrationPhase { STAGING, VERIFYING, VERIFIED }
internal data class HistoryMigrationProgress(val snapshot: String, val phase: HistoryMigrationPhase,
    val stagedChunks: Int, val verifiedChunks: Int, val totalChunks: Int, val stagedBytes: Long) {
    // A verified source snapshot is NOT live history, permission to erase legacy data, or an ACK.
    val serverDeletionEligible: Boolean get() = false
    val legacyRetirementAllowed: Boolean get() = false
}

internal data class MigrationCursor(val chunks: Int, val bytes: Long, val digest: ByteArray)
internal data class MigrationState(val inventory: HistoryMigrationInventory, val writerRun: String,
    val phase: HistoryMigrationPhase, val staged: List<MigrationCursor>, val verified: List<MigrationCursor>) {
    fun progress() = HistoryMigrationProgress(inventory.snapshot, phase, staged.sumOf { it.chunks },
        verified.sumOf { it.chunks }, inventory.sources.sumOf { it.chunks }, staged.sumOf { it.bytes })
}

/** Storage-only kind 10. No network signature format, pickle codec or generic JS bridge. */
internal object MigrationCodec {
    const val MAX_CHUNK = 64 * 1024
    const val MAX_CHUNKS = 131072
    const val MAX_BYTES = 8L * 1024 * 1024 * 1024
    private const val VERSION = 1
    private const val STATE = 1
    private const val CHUNK = 2

    fun initial(source: HistoryMigrationSource): ByteArray =
        VaultFormat.digest(VaultFormat.context("migration-source", VaultFormat.int(source.wire)))

    fun advance(source: HistoryMigrationSource, previous: ByteArray, index: Int, payload: ByteArray): ByteArray {
        demand(previous.size == 32 && index in 0 until MAX_CHUNKS &&
            payload.size in 1..MAX_CHUNK, VaultError.INVALID)
        val input = VaultFormat.context("migration-chunk", VaultFormat.int(source.wire), previous,
            VaultFormat.int(index), payload)
        return try { VaultFormat.digest(input) } finally { input.fill(0) }
    }

    private fun validate(inventory: HistoryMigrationInventory) {
        VaultFormat.id(inventory.snapshot)
        demand(inventory.sources.map { it.source } == HistoryMigrationSource.values().toList(), VaultError.INVALID)
        inventory.sources.forEach {
            demand(it.chunks in 0..MAX_CHUNKS && it.bytes in it.chunks.toLong()..(it.chunks.toLong()*MAX_CHUNK) &&
                it.digest.size == 32, VaultError.INVALID)
            if(it.chunks == 0) demand(VaultFormat.equal(it.digest, initial(it.source)), VaultError.INVALID)
        }
        demand(inventory.sources.sumOf { it.chunks.toLong() } <= MAX_CHUNKS &&
            inventory.sources.sumOf { it.bytes } <= MAX_BYTES, VaultError.INVALID)
    }
    fun inventory(value: HistoryMigrationInventory): ByteArray {
        validate(value)
        return VaultFormat.pack {
            int(VERSION); text(value.snapshot); int(value.sources.size)
            value.sources.forEach { int(it.source.wire); int(it.chunks); long(it.bytes); bytes(it.digest) }
        }
    }
    fun decodeInventory(raw: ByteArray): HistoryMigrationInventory {
        demand(raw.size <= 4096)
        val d=VaultFormat.Decoder(raw); demand(d.int()==VERSION)
        val snapshot=d.text(64); val count=d.int(); demand(count==HistoryMigrationSource.values().size)
        val result=HistoryMigrationInventory(snapshot,List(count) {
            MigrationSourceInventory(HistoryMigrationSource.fromWire(d.int()),d.int(),d.long(),d.bytes(32))
        })
        d.end(); validate(result); return result
    }
    fun fresh(inventory: HistoryMigrationInventory, run: String): MigrationState {
        VaultFormat.id(run)
        fun cursors()=inventory.sources.map { MigrationCursor(0,0,initial(it.source)) }
        return MigrationState(inventory,run,HistoryMigrationPhase.STAGING,cursors(),cursors())
    }
    fun encode(state: MigrationState): ByteArray = VaultFormat.pack {
        int(VERSION);int(STATE);bytes(inventory(state.inventory));text(state.writerRun);int(state.phase.ordinal)
        fun cursor(c: MigrationCursor) { int(c.chunks);long(c.bytes);bytes(c.digest) }
        state.staged.forEach(::cursor);state.verified.forEach(::cursor)
    }
    private fun cursor(d: VaultFormat.Decoder, target: MigrationSourceInventory): MigrationCursor {
        val c=MigrationCursor(d.int(),d.long(),d.bytes(32))
        demand(c.chunks in 0..target.chunks && c.bytes in c.chunks.toLong()..target.bytes && c.digest.size==32)
        demand(c.bytes <= c.chunks.toLong()*MAX_CHUNK)
        if(c.chunks==0)demand(c.bytes==0L && VaultFormat.equal(c.digest,initial(target.source)))
        if(c.chunks==target.chunks)demand(c.bytes==target.bytes && VaultFormat.equal(c.digest,target.digest))
        return c
    }
    fun decode(raw: ByteArray): MigrationState {
        val d=VaultFormat.Decoder(raw);demand(d.int()==VERSION && d.int()==STATE)
        val inv=decodeInventory(d.bytes(4096));val run=d.text(64);VaultFormat.id(run)
        val phase=d.int();demand(phase in HistoryMigrationPhase.values().indices)
        val staged=inv.sources.map { cursor(d,it) };val verified=inv.sources.map { cursor(d,it) };d.end()
        if(phase==HistoryMigrationPhase.STAGING.ordinal)demand(verified.all { it.chunks==0 })
        else demand(staged.map { it.chunks }==inv.sources.map { it.chunks })
        if(phase==HistoryMigrationPhase.VERIFIED.ordinal)demand(verified.map { it.chunks }==inv.sources.map { it.chunks })
        demand(verified.indices.all { verified[it].chunks <= staged[it].chunks })
        return MigrationState(inv,run,HistoryMigrationPhase.values()[phase],staged,verified)
    }
    fun chunk(source: HistoryMigrationSource, index: Int, payload: ByteArray): ByteArray {
        demand(index in 0 until MAX_CHUNKS && payload.size in 1..MAX_CHUNK,VaultError.INVALID)
        return VaultFormat.pack { int(VERSION);int(CHUNK);int(source.wire);int(index);bytes(payload) }
    }
    fun decodeChunk(raw: ByteArray, source: HistoryMigrationSource, index: Int): ByteArray {
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==VERSION && d.int()==CHUNK && d.int()==source.wire && d.int()==index)
        val payload=d.bytes(MAX_CHUNK)
        try { demand(payload.isNotEmpty());d.end();return payload }
        catch(e:Throwable) { payload.fill(0);throw e }
    }
}
