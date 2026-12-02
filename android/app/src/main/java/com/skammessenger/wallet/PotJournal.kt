package com.skammessenger.wallet
import android.content.Context
import com.skammessenger.history.VaultFormat
import com.skammessenger.history.demand
import com.skammessenger.history.VaultError
import org.json.JSONObject
import org.json.JSONArray

/** The account's pot journal: rows in its slot's POT_JOURNAL control family (the phone-wide encrypted files under
 * wallet-v1/pots went 2026-11-28; old files stay unread). */
internal class PotJournal private constructor(
    private val owner:String,
    private val nativeSlot:com.skammessenger.history.NativeAccountSlot,
) {
    fun initialize(){nativeSlot.useWalletPotJournal(false) {raw->validateNativeFrame(raw);null to Unit}}
    fun write(id:String,value:JSONObject)=nativeWrite(id,value)
    fun read(id:String):JSONObject?=nativeRead(id)
    /** Worker-only visitor of every row (transaction/configuration records too, not just queued events). Plain JSONObject
     * values cannot be zeroed: the callback must not retain/export them. */
    fun visitSnapshot(visit:(id:String,record:JSONObject)->Unit):Int=nativeVisit(visit)
    internal fun snapshotBytes():ByteArray=nativeSnapshot()
    fun queue(payload:String){require(PotBridgePolicy.actor(payload)==owner);val id=PotPolicy.hex(PotPolicy.hash(payload.toByteArray(Charsets.UTF_8)));write(id,JSONObject().put("event",payload))}
    fun pending():JSONArray=nativePending()
    fun acknowledge(id:String)=nativeAcknowledge(id)
    /** Exact selected-slot backend. No legacy file/key fallback or source retirement.
     * Stored ciphertext hashes are retained for imported rows; a changed native row
     * has SHA256 of its new exact plaintext, authenticated by the family manifest.
     * Neither hash is a chain confirmation or a common source-retirement receipt. */
    private fun nativeWrite(id:String,value:JSONObject) {
        require(id.matches(ID))
        val slot=nativeSlot
        slot.useWalletPotJournal(true) { raw ->
            nativeEdit(raw) { rows ->
                val plain=value.toString().toByteArray(Charsets.UTF_8)
                var digest:ByteArray?=null;var adopted=false
                try {
                    demand(plain.size<=MAX_PLAIN,VaultError.FULL)
                    NativeWalletAtomicSource.json(plain)
                    val hash=VaultFormat.digest(plain);digest=hash
                    val row=NativePotRow(id,hash,plain)
                    val previous=rows.values.put(id,row);adopted=true;previous?.close()
                    nativeUpdate(rows)
                } finally { if(!adopted) {plain.fill(0);digest?.fill(0)} }
            }
        }
    }
    private fun nativeRead(id:String):JSONObject? {
        require(id.matches(ID))
        val slot=nativeSlot
        return slot.useWalletPotJournal(false) { raw ->
            nativeRows(raw).use { rows -> null to rows.values[id]?.let {NativeWalletAtomicSource.json(it.plain)} }
        }
    }
    private fun nativePending():JSONArray {
        val slot=nativeSlot
        return slot.useWalletPotJournal(false) { raw ->
            nativeRows(raw).use { rows ->
                val out=JSONArray()
                for((id,row) in rows.values)NativeWalletAtomicSource.json(row.plain).optString("event")
                    ?.takeIf {it.isNotBlank()}?.let {out.put(JSONObject().put("id",id).put("payload",it))}
                null to out
            }
        }
    }
    private fun nativeAcknowledge(id:String) {
        require(id.matches(ID))
        val slot=nativeSlot
        slot.useWalletPotJournal(true) { raw ->
            nativeEdit(raw) { rows ->
                val previous=rows.values[id]
                val value=previous?.let {NativeWalletAtomicSource.json(it.plain)}
                if(value==null || !value.has("event"))return@nativeEdit null to Unit
                value.remove("event")
                if(value.length()==0)rows.values.remove(id)?.close()
                else {
                    val plain=value.toString().toByteArray(Charsets.UTF_8)
                    var digest:ByteArray?=null;var adopted=false
                    try {
                        demand(plain.size<=MAX_PLAIN,VaultError.FULL);NativeWalletAtomicSource.json(plain)
                        val hash=VaultFormat.digest(plain);digest=hash
                        val row=NativePotRow(id,hash,plain)
                        rows.values[id]=row;adopted=true;previous!!.close()
                    } finally {if(!adopted) {plain.fill(0);digest?.fill(0)}}
                }
                nativeUpdate(rows)
            }
        }
    }
    private fun nativeVisit(visit:(String,JSONObject)->Unit):Int {
        val slot=nativeSlot
        // Hold the existing native root actor through the caller's actual visitor.
        // Copy/decode is under Store; arbitrary visit runs OUTSIDE its monitor.
        return slot.withWalletPotJournalUse {
            val raw=nativeSnapshot()
            try {nativeRows(raw).use {rows->
                for((id,row) in rows.values) {slot.requireWalletOwner();visit(id,NativeWalletAtomicSource.json(row.plain));slot.requireWalletOwner()}
                rows.values.size
            }} finally {raw.fill(0)}
        }
    }
    private fun nativeSnapshot():ByteArray {
        val slot=nativeSlot
        var owned:ByteArray?=null
        try {
            val result=slot.useWalletPotJournal(false) {bytes->
                val copy=bytes.copyOf();owned=copy;null to copy
            }
            owned=null;return result
        } finally {owned?.fill(0)}
    }
    private fun nativeUpdate(rows:NativePotRows):Pair<ByteArray?,Unit> {
        val owned=encodeNativeRows(rows)
        try {return owned to Unit} catch(original:Throwable) {owned.fill(0);throw original}
    }
    /** Keep the produced plaintext frame local through actual row cleanup. Store
     * receives ownership only when the entire codec callback has returned. */
    private fun nativeEdit(raw:ByteArray,edit:(NativePotRows)->Pair<ByteArray?,Unit>):Pair<ByteArray?,Unit> {
        var pending:ByteArray?=null
        try {
            val result=nativeRows(raw).use {rows->
                val produced=edit(rows);pending=produced.first;produced
            }
            pending=null;return result
        } finally {pending?.fill(0)}
    }
    private class NativePotRow(val id:String,val hash:ByteArray,val plain:ByteArray):java.io.Closeable {
        override fun close() {hash.fill(0);plain.fill(0)}
    }
    private class NativePotRows:java.io.Closeable {
        val values=java.util.TreeMap<String,NativePotRow>()
        override fun close() {values.values.forEach {it.close()};values.clear()}
    }

    companion object {
        /** Borrowed frame validation only; missing family is not a legacy lookup.
         * Native methods retain ALL signed/config/transaction rows, not only events. */
        internal fun validateNativeFrame(raw:ByteArray) {nativeRows(raw).close()}
        internal fun forNativeSlot(context:Context,slot:com.skammessenger.history.NativeAccountSlot):PotJournal {
            return slot.withWalletPotJournalUse {
                slot.useWalletPotJournal(false) {raw->validateNativeFrame(raw);null to Unit}
                PotJournal(slot.account.account,slot)
            }
        }
        private fun nativeRows(raw:ByteArray):NativePotRows {
            demand(raw.size<=16*1024*1024,VaultError.FULL)
            val rows=NativePotRows()
            try {
                if(raw.isEmpty())return rows // Exact captured absent source, with an existing manifest.
                val decoder=VaultFormat.Decoder(raw)
                demand(decoder.int()==1);val count=decoder.int();demand(count in 0..4096)
                var previous:String?=null
                repeat(count) {
                    val id=decoder.text(64);demand(id.matches(ID));demand(previous==null || previous!!<id)
                    var hash:ByteArray?=null;var plain:ByteArray?=null;var adopted=false
                    try {
                        val fingerprint=decoder.bytes(32);hash=fingerprint;demand(fingerprint.size==32)
                        val text=decoder.bytes(MAX_PLAIN);plain=text;NativeWalletAtomicSource.json(text)
                        val row=NativePotRow(id,fingerprint,text);rows.values[id]=row;adopted=true;previous=id
                    } finally {if(!adopted) {hash?.fill(0);plain?.fill(0)}}
                }
                decoder.end();return rows
            } catch(original:Throwable) {rows.close();throw original}
        }
        private fun encodeNativeRows(rows:NativePotRows):ByteArray {
            demand(rows.values.size<=4096,VaultError.FULL)
            var size=8L
            for((id,row) in rows.values) {
                demand(id.matches(ID) && row.hash.size==32 && row.plain.size<=MAX_PLAIN)
                size+=108L+row.plain.size;demand(size<=16L*1024*1024,VaultError.FULL)
            }
            return VaultFormat.pack {int(1);int(rows.values.size)
                for((id,row) in rows.values) {text(id);bytes(row.hash);bytes(row.plain)}
            }
        }

        private val ID=Regex("[0-9a-f]{64}");private const val MAX_PLAIN=250_000}
}
