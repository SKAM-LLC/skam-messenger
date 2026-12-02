package com.skammessenger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom

/** Common bounded opaque wake queue. No slot/account index, decryption key or message ACK.
 * NativePushWake admits the exact service discriminator; this primitive never decrypts or invokes JS.
 * Ids identify ciphertext only, never a chat or an authenticated recipient. */
internal class NativePushHintQueue(context:Context, private val clock:()->Long={System.currentTimeMillis()}) : Closeable {
    companion object {
        const val LIMIT=64
        const val TTL=86400000L
        private const val MAX_TIME=9007199254740991L
        private const val PAD=2048
        private val alphabet=Regex("[A-Za-z0-9_-]+")
        private val idFormat=Regex("[A-Za-z0-9_-]{21}[AQgw]")
        private fun raw(box:String):ByteArray {
            require(box.length in 40..1403 && alphabet.matches(box))
            when(box.length%4) {
                1 -> throw IllegalArgumentException("Invalid push box")
                2 -> require(box.last() in "AQgw")
                3 -> require(box.last() in "AEIMQUYcgkosw048")
            }
            return requireNotNull(PushPrivacy.base64url(box)).also { require(it.size in 30..1052) }
        }
        /** Canonical ciphertext syntax only, no decryption/slot/Keystore/disk access. */
        fun saneBox(box:String):Boolean = try { raw(box).also { it.fill(0) };true } catch(_:IllegalArgumentException) { false }
    }
    internal data class Item(val id:String,val box:String) {
        override fun toString()="NativePushHintQueue.Item(redacted)"
    }
    internal data class Added(val id:String,val duplicate:Boolean,val evicted:Boolean)
    private val directory=File(context.noBackupFilesDir,"native-push-hints-v2")
    private val lockFile:RandomAccessFile
    private val lock:java.nio.channels.FileLock
    private val sql:SQLiteDatabase
    private var closed=false
    init {
        offMain()
        check(directory.mkdirs() || directory.isDirectory)
        lockFile=RandomAccessFile(File(directory,"queue.lock"),"rw")
        lock=try { lockFile.channel.tryLock() ?: error("Push queue unavailable") }
            catch(e:Exception) { lockFile.close();throw IllegalStateException("Push queue unavailable") }
        var opened:SQLiteDatabase?=null
        try {
            sql=SQLiteDatabase.openOrCreateDatabase(File(directory,"queue.sqlite"),null)
            opened=sql
            sql.enableWriteAheadLogging();sql.execSQL("PRAGMA synchronous=FULL")
            sql.rawQuery("PRAGMA synchronous",null).use { check(it.moveToFirst() && it.getInt(0)==2) }
            transaction {
                when(sql.version) {
                    0 -> {
                        sql.execSQL("CREATE TABLE hints(id TEXT PRIMARY KEY,digest BLOB NOT NULL UNIQUE,received INTEGER NOT NULL,expires INTEGER NOT NULL,body BLOB NOT NULL)")
                        sql.execSQL("CREATE TABLE fence(id INTEGER PRIMARY KEY CHECK(id=1),observed INTEGER NOT NULL)")
                        sql.execSQL("INSERT INTO fence VALUES(1,0)")
                        sql.version=1
                    }
                    1 -> Unit
                    else -> error("Push queue format unavailable")
                }
            }
        } catch(e:Throwable) { opened?.close();lock.release();lockFile.close();throw e }
    }
    private fun offMain()=check(Looper.myLooper()!=Looper.getMainLooper()) { "Push queue work must run off UI thread" }
    private fun <T> transaction(block:()->T):T {
        check(!closed);sql.beginTransaction()
        try { val value=block();sql.setTransactionSuccessful();return value }
        finally { sql.endTransaction() }
    }
    /** Local retention, not sender expiry authority. A wall-clock rollback cannot restore an expired row.
     * A large forward clock change may discard hints early; actual message queue remains authoritative. */
    private fun now():Long {
        val sample=clock();require(sample in 0..MAX_TIME-TTL)
        val observed=sql.rawQuery("SELECT observed FROM fence WHERE id=1",null).use {
            check(it.moveToFirst());val value=it.getLong(0);check(value in 0..MAX_TIME-TTL && !it.moveToNext());value
        }
        val time=maxOf(sample,observed)
        sql.execSQL("UPDATE fence SET observed=? WHERE id=1",arrayOf(time))
        sql.delete("hints","expires<=?",arrayOf(time.toString()))
        return time
    }
    @Synchronized fun add(box:String):Added {
        offMain()
        val bytes=raw(box)
        val digest=MessageDigest.getInstance("SHA-256").digest(bytes)
        bytes.fill(0)
        return transaction {
            val time=now()
            val existing=sql.rawQuery("SELECT id FROM hints WHERE hex(digest)=?",arrayOf(digest.joinToString("") { "%02X".format(it) })).use {
                if(it.moveToFirst()) { val found=it.getString(0);check(idFormat.matches(found) && !it.moveToNext());found } else null
            }
            if(existing!=null)return@transaction Added(existing,true,false) // No expiry extension.
            val count=sql.rawQuery("SELECT count(*) FROM hints",null).use { check(it.moveToFirst());it.getInt(0) }
            check(count in 0..LIMIT)
            val evicted=count==LIMIT
            if(evicted)sql.execSQL("DELETE FROM hints WHERE id=(SELECT id FROM hints ORDER BY received,id LIMIT 1)")
            val id=android.util.Base64.encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) },android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            val body=ByteArray(PAD).also { SecureRandom().nextBytes(it) }
            val text=box.toByteArray(Charsets.US_ASCII)
            body[0]=(text.size ushr 8).toByte();body[1]=text.size.toByte();text.copyInto(body,2)
            try {
                sql.insertOrThrow("hints",null,ContentValues().apply {
                    put("id",id);put("digest",digest);put("received",time);put("expires",time+TTL);put("body",body)
                })
            } finally { body.fill(0);text.fill(0);digest.fill(0) }
            Added(id,false,evicted)
        }
    }
    /** Native caller tries this page against ONLY its user-opened slot. An unmatched row stays opaque.
     * Item possession never authorizes navigation, contacts, deletion of messages or storage ACKs. */
    @Synchronized fun page(limit:Int=16):List<Item> {
        offMain();require(limit in 1..LIMIT)
        return transaction {
            now()
            sql.rawQuery("SELECT id,CASE WHEN length(body)=2048 THEN body ELSE NULL END,CASE WHEN length(digest)=32 THEN digest ELSE NULL END FROM hints ORDER BY received,id LIMIT ?",arrayOf(limit.toString())).use { cursor ->
                val items=ArrayList<Item>()
                while(cursor.moveToNext()) {
                    val id=cursor.getString(0)
                    val body=if(cursor.isNull(1))null else cursor.getBlob(1)
                    val digest=if(cursor.isNull(2))null else cursor.getBlob(2)
                    val item=try {
                        require(idFormat.matches(id) && body!=null && body.size==PAD && digest!=null && digest.size==32)
                        val size=((body[0].toInt() and 255) shl 8) or (body[1].toInt() and 255)
                        require(size in 40..1403)
                        val box=String(body,2,size,Charsets.US_ASCII)
                        val decoded=raw(box)
                        try { require(MessageDigest.isEqual(digest,MessageDigest.getInstance("SHA-256").digest(decoded))) }
                        finally { decoded.fill(0) }
                        Item(id,box)
                    } catch(_:IllegalArgumentException) { null }
                    finally { body?.fill(0);digest?.fill(0) }
                    if(item!=null)items.add(item)
                    else sql.delete("hints","id=?",arrayOf(id)) // Advisory damaged row cannot block the next hint.

                }
                items
            }
        }
    }
    /** Removes only this ciphertext after authenticated processing or generic user dismissal.
     * It is deliberately not a durable-delivery receipt. Missing ids are idempotent. */
    @Synchronized fun remove(id:String):Boolean {
        offMain();require(idFormat.matches(id))
        return transaction { now();sql.delete("hints","id=?",arrayOf(id))==1 }
    }
    /** Required at emergency/reset integration. Common queue has no account attribution to preserve.
     * No ordinary slot erase calls this primitive. No filesystem/flash secure-erasure claim. */
    @Synchronized fun discardAll() {
        offMain();transaction { now();sql.delete("hints",null,null);Unit }
    }
    @Synchronized override fun close() {
        if(closed)return
        closed=true
        try { sql.close() } finally { lock.release();lockFile.close() }
    }
}
