package com.skammessenger.history

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/** Every query of the vault made a new 2 MiB CursorWindow - mapped when filled and
 * unmapped when the cursor closed, each unmap a TLB shootdown across all cores (~20 % of the intake's and of the list's
 * thread). A cursor of the vault takes its window from its thread's small pool and gives it back on close; a window is
 * cleared before each use and never shared by two open cursors (a nested query takes another one). */
private object CursorWindows {
    private const val KEEP = 2
    private val free = ThreadLocal<ArrayDeque<android.database.CursorWindow>>()
    fun take(): android.database.CursorWindow {
        val pool = free.get()
        val kept = pool?.removeLastOrNull()
        return kept?.also { it.clear() } ?: android.database.CursorWindow("vault")
    }
    fun give(window: android.database.CursorWindow) {
        val pool = free.get() ?: ArrayDeque<android.database.CursorWindow>().also { free.set(it) }
        if (pool.size < KEEP) { window.clear(); pool.addLast(window) } else window.close()
    }
}
private class PooledWindowCursor(driver: android.database.sqlite.SQLiteCursorDriver, editTable: String?,
                                 query: android.database.sqlite.SQLiteQuery) : android.database.sqlite.SQLiteCursor(driver, editTable, query) {
    // The pooled window is there before the first fill (which only clears a window it finds), and is taken off before the
    // cursor's own closing would close it. Only the thread that took it gives it back: a cursor left open is closed by the
    // finalizer, possibly after its window's own finalizer freed the native part - that window is only closed (a no-op then).
    private val takenOn = Thread.currentThread()
    init { mWindow = CursorWindows.take() }
    override fun close() {
        val window = mWindow
        mWindow = null
        super.close()
        if (window != null) { if (Thread.currentThread() === takenOn) CursorWindows.give(window) else window.close() }
    }
}

/** A single DB and WAL, not a database per account. A lifetime file lock excludes other processes. */
internal class VaultDatabase(context: Context) : Closeable {
    val directory = directory(context)
    val media = File(directory, "media")
    private val lockFile: RandomAccessFile
    private val fileLock: java.nio.channels.FileLock
    val sql: SQLiteDatabase
    init {
        demand(directory.mkdirs() || directory.isDirectory, VaultError.UNAVAILABLE)
        lockFile = RandomAccessFile(File(directory, "store.lock"), "rw")
        fileLock = try { lockFile.channel.tryLock() ?: throw VaultException(VaultError.UNAVAILABLE) }
            catch (e: Exception) { lockFile.close(); throw VaultException(VaultError.UNAVAILABLE) }
        var opened: SQLiteDatabase? = null
        try {
            val path = File(directory, FILE)
            if (!path.exists()) {
                demand(!File(directory,"published").exists(), VaultError.UNAVAILABLE)
                createEmptyDatabase(path)
            }
            sql = SQLiteDatabase.openDatabase(path.path, { _, driver, editTable, query -> PooledWindowCursor(driver, editTable, query) },
                SQLiteDatabase.OPEN_READWRITE)
            opened = sql
            sql.enableWriteAheadLogging()
            sql.execSQL("PRAGMA synchronous=FULL")
            sql.execSQL("PRAGMA foreign_keys=ON")
            sql.rawQuery("PRAGMA synchronous", null).use { demand(it.moveToFirst() && it.getInt(0) == 2) }
            // Android checkpoints the WAL every 100 pages on the committing thread - 8.5 % of
            // the intake thread on the emulator's profile, the same hot pages copied into the file again and again. Every 1000
            // pages (SQLite's own default) copies each of them a tenth as often; FULL sync stays. Set on the writing (primary)
            // connection, which a transaction holds.
            sql.beginTransaction()
            try { sql.rawQuery("PRAGMA wal_autocheckpoint=1000", null).use { demand(it.moveToFirst() && it.getInt(0) == 1000) };sql.setTransactionSuccessful() }
            finally { sql.endTransaction() }
            demand(sql.version in 1..2) // Schema 2 adds the always-present pool controller; record AAD remains v1.
            val published=File(directory,"published")
            if(!published.exists()) {
                java.io.FileOutputStream(published).use { it.write(byteArrayOf(1));it.fd.sync() }
                val fd=android.system.Os.open(directory.path,android.system.OsConstants.O_RDONLY,0)
                try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
            }
            demand(media.mkdirs() || media.isDirectory, VaultError.UNAVAILABLE)
        } catch (e: Throwable) { opened?.close(); fileLock.release(); lockFile.close(); throw e }
    }
    /** No keys or account can exist in this staging DB. Publish its committed schema atomically. */
    private fun createEmptyDatabase(path: File) {
        val staging = File(directory, "store.creating")
        // A crash during first schema creation can only leave this account-free staging database.
        listOf(staging, File(directory,"store.creating-journal"), File(directory,"store.creating-wal"),
            File(directory,"store.creating-shm")).forEach { demand(!it.exists() || it.delete(), VaultError.UNAVAILABLE) }
        SQLiteDatabase.openOrCreateDatabase(staging, null).use { initial ->
            initial.execSQL("PRAGMA synchronous=FULL")
            initial.beginTransaction()
            try {
                initial.execSQL("CREATE TABLE meta (name TEXT PRIMARY KEY, value BLOB NOT NULL)")
                initial.execSQL("CREATE TABLE slots (position INTEGER PRIMARY KEY, generation BLOB NOT NULL, aliases BLOB NOT NULL, header BLOB NOT NULL, allocation BLOB NOT NULL, state INTEGER NOT NULL, replacement BLOB NOT NULL)")
                initial.execSQL("CREATE TABLE records (id TEXT PRIMARY KEY, box BLOB NOT NULL)")
                initial.execSQL("CREATE TABLE lookups (token TEXT NOT NULL, record_id TEXT NOT NULL REFERENCES records(id) ON DELETE CASCADE, PRIMARY KEY(token,record_id))")
                initial.execSQL("CREATE TABLE pool (position INTEGER PRIMARY KEY, box BLOB NOT NULL)")
                initial.execSQL("INSERT INTO meta(name,value) VALUES('layout-intent',?)", arrayOf(byteArrayOf(1)))
                initial.execSQL("INSERT INTO meta(name,value) VALUES('chat-directory-format',?)", arrayOf(byteArrayOf(1)))
                initial.version = VaultFormat.VERSION
                initial.setTransactionSuccessful()
            } finally { initial.endTransaction() }
        }
        RandomAccessFile(staging, "rw").use { it.fd.sync() }
        demand(staging.renameTo(path), VaultError.UNAVAILABLE)
        val fd=android.system.Os.open(directory.path,android.system.OsConstants.O_RDONLY,0)
        try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
    }
    fun <T> tx(block: () -> T): T {
        if (inBatch() && sql.inTransaction()) return savepoint(block)
        val outermost = !sql.inTransaction()
        if (outermost) wrote = false
        sql.beginTransaction()
        try { val result = block(); sql.setTransactionSuccessful(); return result }
        finally {
            // FULL commit finishes before the caller receives a result.
            try { IntakeClock.spot(if (wrote) "commit" else "commitR") { sql.endTransaction() } }
            finally { if (outermost) dropScratch() }
        }
    }
    /** Whether the running transaction wrote a record, a lookup or a meta
     * value through [meta] - its commit is timed as "commit", one that only read as "commitR" (a meta row deleted straight
     * through [sql], off the intake path, is timed as "commitR"). A timing label only. */
    private var wrote = false
    /** Many units of work - each one transaction of its
     * own until now - in ONE commit. Inside [block] every [tx] on this thread is a SAVEPOINT instead: released when its block
     * returns, rolled back to (its writes undone) when it throws, exactly as its own commit or rollback did, the FULL commit
     * aside, which is the batch's. A unit that throws is undone alone and the batch goes on or ends as its caller decides.
     * No Android nested transaction runs inside (a failed one would roll the whole batch back at its end). Needs SQLite
     * savepoints through execSQL: Android 9 and later read "ROLLBACK TO" as a plain statement ([BATCHES]). */
    fun <T> batch(block: () -> T): T {
        demand(BATCHES && !sql.inTransaction() && batchThread == null, VaultError.INVALID)
        return tx {
            batchThread = Thread.currentThread(); broken = false
            try { val result = block(); demand(!broken && savepoints == 0, VaultError.UNAVAILABLE); result }
            finally { batchThread = null }
        }
    }
    fun inBatch(): Boolean = batchThread === Thread.currentThread()
    @Volatile private var batchThread: Thread? = null
    private var savepoints = 0
    private var broken = false
    private fun <T> savepoint(block: () -> T): T {
        val name = "vsp" + (++savepoints)
        try {
            sql.execSQL("SAVEPOINT $name")
            val result = try { block() } catch (e: Throwable) {
                // What this transaction keeps in memory may hold the undone writes: it forgets them first.
                tell { it.rolledBack() }
                // Its writes undone; if even that fails the batch must not commit ([batch] refuses a broken one).
                try { sql.execSQL("ROLLBACK TO $name"); sql.execSQL("RELEASE $name") } catch (x: Throwable) { broken = true; e.addSuppressed(x) }
                throw e
            }
            try { sql.execSQL("RELEASE $name") } catch (x: Throwable) { broken = true; throw x }
            return result
        } finally { savepoints-- }
    }
    /** What a transaction keeps in memory while it runs (decrypted records it already
     * read, see NativeHistoryStore.RowCache). Wiped when the outermost transaction ends, committed or not. */
    interface TxScratch {
        fun wipe()
        /** Record [id]'s box is being replaced or removed in this transaction. */
        fun recordChanged(id: String) {}
        /** New lookups are being added for these tokens in this transaction. */
        fun tokensAdded(tokens: Collection<String>) {}
        /** A savepoint of this transaction is rolled back: what was kept from inside it is gone from disk. */
        fun rolledBack() { wipe() }
    }
    /** Every record write of a transaction passes here first ([insert], [replace], [remove], [link], a savepoint's rollback),
     * so what the transaction keeps in memory (NativeHistoryStore.RowCache) never outlives the record on disk. */
    private fun tell(what: (TxScratch) -> Unit) {
        val held = scratches ?: return
        if (scratchThread !== Thread.currentThread()) return
        held.values.forEach(what)
    }
    /** A record write that failed may have made SQLite roll the whole transaction back itself (SQLITE_FULL, IOERR; review
     * 2026-11-23): what the transaction keeps in memory is forgotten before the failure goes on. */
    private inline fun <T> writing(block: () -> T): T =
        try { wrote = true; block() } catch (e: android.database.SQLException) { tell { it.rolledBack() }; throw e }
    @Volatile private var scratches: HashMap<Class<*>, TxScratch>? = null
    @Volatile private var scratchThread: Thread? = null
    /** The running transaction's scratch of [type], made on first use; null outside a transaction or on another thread than
     * the one that holds it. */
    fun <T : TxScratch> scratch(type: Class<T>, make: () -> T): T? {
        if (!sql.inTransaction()) return null
        val current = Thread.currentThread()
        val held = scratches
        if (held != null && scratchThread !== current) return null
        val map = held ?: HashMap<Class<*>, TxScratch>().also { scratches = it; scratchThread = current }
        @Suppress("UNCHECKED_CAST") return (map[type] as T?) ?: make().also { map[type] = it }
    }
    private fun dropScratch() {
        val held = scratches ?: return
        if (scratchThread !== Thread.currentThread()) return
        scratches = null; scratchThread = null
        held.values.forEach { it.wipe() }
    }
    /** A record's id, box size and nonce (one small read: the box stays on disk). A box is written whole with a fresh random
     * nonce every time, so the same id and nonce mean the same bytes. SQLite reads a whole blob for substr(), so the nonce is
     * taken only from boxes up to [PROBE_NONCE_MAX] (length() reads no content); a larger one has none ([Probe.nonce] empty) and
     * is never kept by a cache. */
    class Probe(val id: String, val size: Int, val nonce: ByteArray) { val hasNonce get() = nonce.size == 24 }
    fun tokenProbe(token: String): Probe? {
        if(!sql.inTransaction()) return tx { tokenProbe(token) }
        return sql.rawQuery(
            "SELECT records.id,length(records.box),CASE WHEN length(records.box)<=$PROBE_NONCE_MAX THEN substr(records.box,1,24) ELSE x'' END " +
                "FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",arrayOf(token)
        ).use { c -> if(!c.moveToFirst())null else {
            val value=Probe(c.getString(0),c.getInt(1),c.getBlob(2) ?: ByteArray(0))
            demand(!c.moveToNext() && (value.nonce.size==24 || (value.nonce.isEmpty() && value.size>PROBE_NONCE_MAX)));value
        } }
    }
    /** A record found by its unique lookup in ONE read: its
     * id, box size and, up to [PROBE_NONCE_MAX], the whole box; a larger box is read with [recordBox]. */
    class Fetched(val id: String, val size: Int, val box: ByteArray?)
    fun tokenFetch(token: String): Fetched? {
        if(!sql.inTransaction()) return tx { tokenFetch(token) }
        return sql.rawQuery(
            "SELECT records.id,length(records.box),CASE WHEN length(records.box)<=$PROBE_NONCE_MAX THEN records.box ELSE NULL END " +
                "FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",arrayOf(token)
        ).use { c -> if(!c.moveToFirst())null else {
            val id=c.getString(0);val size=c.getInt(1);val box=if(c.isNull(2))null else c.getBlob(2)
            try { demand(!c.moveToNext() && size in 40..VaultFormat.MAX_DM_RECORD && (box==null)==(size>PROBE_NONCE_MAX) && (box==null || box.size==size)) }
            catch(e:Throwable) { box?.fill(0);throw e }
            Fetched(id,size,box)
        } }
    }
    fun meta(name: String): ByteArray? = sql.rawQuery("SELECT value FROM meta WHERE name=?", arrayOf(name)).use {
        if (it.moveToFirst()) it.getBlob(0) else null
    }
    fun meta(name: String, value: ByteArray) {
        wrote = true
        sql.insertWithOnConflict("meta", null, ContentValues().apply { put("name", name); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE)
            .also { demand(it != -1L, VaultError.UNAVAILABLE) }
    }
    fun tokenRow(token: String): Pair<String, ByteArray>? {
        if(!sql.inTransaction()) return tx { tokenRow(token) }
        val metadata=sql.rawQuery(
            "SELECT records.id,length(records.box) FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",arrayOf(token)
        ).use { c -> if(!c.moveToFirst())null else {
            val value=c.getString(0) to c.getInt(1);demand(!c.moveToNext());value
        } } ?: return null
        return metadata.first to recordBox(metadata.first,metadata.second)
    }
    /** CursorWindow is commonly 2 MiB: never put the full padded Olm blob in it.
     * All pieces are read from the SAME SQLite snapshot and then authenticated as one AEAD box. */
    fun recordBox(id:String,size:Int):ByteArray {
        demand(sql.inTransaction(),VaultError.INVALID);VaultFormat.id(id)
        demand(size in 40..VaultFormat.MAX_DM_RECORD)
        val result=ByteArray(size)
        try {
            var offset=0
            while(offset<size) {
                val count=minOf(524288,size-offset)
                val chunk=sql.rawQuery("SELECT substr(box,?,?),length(box) FROM records WHERE id=?",
                    arrayOf((offset+1).toString(),count.toString(),id)).use { c ->
                    demand(c.moveToFirst() && c.getInt(1)==size)
                    c.getBlob(0).also { demand(it.size==count && !c.moveToNext()) }
                }
                try { chunk.copyInto(result,offset) } finally { chunk.fill(0) }
                offset+=count
            }
            return result
        } catch(e:Throwable) { result.fill(0);throw e }
    }
    fun insert(id: String, box: ByteArray, tokens: List<String>, shared: Boolean = false) {
        if (!shared) tokens.forEach { demand(tokenRow(it) == null, VaultError.CONFLICT) }
        tell { it.tokensAdded(tokens) }
        writing {
            sql.insertOrThrow("records", null, ContentValues().apply { put("id", id); put("box", box) })
            tokens.forEach { token -> sql.insertOrThrow("lookups", null, ContentValues().apply { put("token", token); put("record_id", id) }) }
        }
    }
    /** Public format capability for newly created base stores; never inferred from an empty query. */
    fun chatDirectoryReady():Boolean {
        val value=meta("chat-directory-format") ?: return false
        demand(value.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);return true
    }
    /** Add an opaque collection index inside its caller's FULL transaction. No plaintext owner or peer. */
    fun link(token:String,id:String) {
        demand(sql.inTransaction(),VaultError.INVALID);VaultFormat.id(token);VaultFormat.id(id)
        tell { it.tokensAdded(listOf(token)) }
        writing { sql.insertWithOnConflict("lookups",null,ContentValues().apply { put("token",token);put("record_id",id) },SQLiteDatabase.CONFLICT_IGNORE) }
        sql.rawQuery("SELECT 1 FROM lookups WHERE token=? AND record_id=?",arrayOf(token,id)).use {
            demand(it.moveToFirst() && !it.moveToNext(),VaultError.UNAVAILABLE)
        }
    }
    fun replace(id: String, box: ByteArray) {
        tell { it.recordChanged(id) }
        demand(writing { sql.update("records", ContentValues().apply { put("box", box) }, "id=?", arrayOf(id)) } == 1)
    }
    fun remove(id: String) { tell { it.recordChanged(id) }; writing { sql.delete("records", "id=?", arrayOf(id)) } }
    override fun close() { try { sql.close() } finally { fileLock.release(); lockFile.close() } }
    companion object { val BATCHES = android.os.Build.VERSION.SDK_INT >= 28
        private const val FILE = "store.sqlite"
        private fun directory(context: Context) = File(context.noBackupFilesDir, "native-history-v1")
        /** Whether this phone has a vault at all (none before the first start makes it). */
        fun exists(context: Context) = File(directory(context), FILE).exists()
        /** The largest box whose nonce a probe reads ([tokenProbe]). */
        const val PROBE_NONCE_MAX = 65536 }
}
