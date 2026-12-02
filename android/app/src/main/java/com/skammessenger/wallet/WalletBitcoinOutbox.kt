package com.skammessenger.wallet

import android.content.Context
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.WalletControlFamily
import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException

/** Signed Bitcoin transfers kept before broadcast, in the account slot's control family (the phone-wide file under
 * wallet-v1 went 2026-11-28; an old file stays unread). */
internal class WalletBitcoinOutbox private constructor(private val nativeSlot:NativeAccountSlot) {
    data class Entry(val signed:WalletSignedBitcoin,val to:String,val amount:String,val fee:String,val status:String)
    fun entries():List<Entry> = nativeEntries()
    internal fun snapshotBytes():ByteArray = nativeSnapshot()
    private fun parseEntries(root:JSONObject,strict:Boolean=false):List<Entry> {
        if(strict) {
            require(root.keys().asSequence().toSet()==setOf("version","entries"))
            val version=root.get("version")
            require(version is Int || version is Long || version is BigInteger)
            require(version.toString()=="1")
        }
        require(root.getInt("version")==1)
        val array=root.getJSONArray("entries");require(array.length()<=200)
        val hashes=HashSet<String>()
        return (0 until array.length()).map {i->val row=array.getJSONObject(i)
            if(strict) {
                val fields=setOf("hash","raw","to","amount","fee","status")
                require(row.keys().asSequence().toSet()==fields)
                require(fields.all{row.get(it) is String})
            }
            Entry(WalletSignedBitcoin(row.getString("raw"),row.getString("hash")),row.getString("to"),row.getString("amount"),row.getString("fee"),row.getString("status")).also {
                if(strict)require(hashes.add(it.signed.hash))
                validate(it)
            }
        }
    }
    private fun validate(e:Entry) {
        e.signed.validate();WalletBitcoinKeys.recipient(e.to);WalletAmount.parseTransfer(e.amount,0);WalletAmount.parse(e.fee,0)
        require(e.status in setOf("unknown","submitted","confirmed","reverted"))
    }
    fun add(signed:WalletSignedBitcoin,draft:WalletBitcoinDraft):Entry = nativeAdd(signed,draft)
    fun update(hash:String,status:String) = nativeUpdate(hash,status)
    /** Never broadcast or signing. Entries/JSON Strings are caller-owned copies and cannot be physically unread. */
    fun pending():List<Entry> = nativeSlot.useWalletSignedOutbox(nativeFamily,false,::nativeValidate) {raw->
        null to parseEntries(nativeRoot(raw),strict=true).filter {it.status=="unknown" || it.status=="submitted"}
    }
    private val nativeFamily:WalletControlFamily get()=WalletControlFamily.BITCOIN_OUTBOX
    private fun nativeValidate(raw:ByteArray) {
        if(raw.isEmpty())return // Authenticated absent family, not missing custody.
        try {require(raw.size<=4_194_304);parseEntries(NativeWalletAtomicSource.json(raw),strict=true)}
        catch(_:Exception) {throw VaultException(VaultError.CORRUPT)}
    }
    private fun nativeRoot(raw:ByteArray):JSONObject = if(raw.isEmpty())
        JSONObject().put("version",1).put("entries",JSONArray()) else NativeWalletAtomicSource.json(raw)
    private fun nativeEntries():List<Entry> = nativeSlot.useWalletSignedOutbox(nativeFamily,false,::nativeValidate) {raw->
        null to parseEntries(nativeRoot(raw),strict=true)
    }
    private fun nativeSnapshot():ByteArray = nativeSlot.snapshotWalletSignedOutbox(nativeFamily,::nativeValidate)
    private fun <T> nativeEncoded(root:JSONObject,result:T):Pair<ByteArray?,T> {
        val bytes=root.toString().toByteArray(Charsets.UTF_8)
        try {if(bytes.size>4_194_304)throw VaultException(VaultError.FULL);nativeValidate(bytes);return bytes to result}
        catch(original:Throwable) {bytes.fill(0);throw original}
    }
    private fun nativeAdd(signed:WalletSignedBitcoin,draft:WalletBitcoinDraft):Entry =
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            signed.validate()
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val e=Entry(signed,draft.to,draft.amount.toString(),draft.fee.toString(),"unknown");validate(e)
            val existing=old.firstOrNull {it.signed.hash==signed.hash}
            if(existing!=null) {
                require(existing.signed.raw==signed.raw)
                null to existing
            } else {
                check(old.none {it.status=="unknown" || it.status=="submitted"}) {"Сначала проверьте незавершённую операцию"}
                if(old.size>=200)throw VaultException(VaultError.FULL) // Never evict a signed native operation.
                root.getJSONArray("entries").put(JSONObject().put("hash",e.signed.hash).put("raw",e.signed.raw).put("to",e.to).put("amount",e.amount).put("fee",e.fee).put("status",e.status))
                nativeEncoded(root,e)
            }
        }
    private fun nativeUpdate(hash:String,status:String) {
        require(status in setOf("unknown","submitted","confirmed","reverted"))
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val index=old.indexOfFirst {it.signed.hash==hash};check(index>=0)
            if(old[index].status==status)null to Unit
            else {root.getJSONArray("entries").getJSONObject(index).put("status",status);nativeEncoded(root,Unit)}
        }
    }
    companion object {
        /** Exact native owning Slot only. */
        internal fun forNativeSlot(context:Context,slot:NativeAccountSlot):WalletBitcoinOutbox =
            slot.withWalletPotJournalUse {
                val facade=WalletBitcoinOutbox(slot)
                facade.entries();facade
            }
    }
}
