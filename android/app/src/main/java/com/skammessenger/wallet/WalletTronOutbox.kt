package com.skammessenger.wallet

import android.content.Context
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.WalletControlFamily
import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException

/** Signed Tron transfers kept before broadcast, in the account slot's control family (the phone-wide file under wallet-v1
 * went 2026-11-28; an old file stays unread). */
internal class WalletTronOutbox private constructor(private val nativeSlot:NativeAccountSlot) {
    data class Entry(val signed:WalletSignedTron,val to:String,val amount:String,val token:Boolean,val fee:String,val status:String)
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
                val strings=setOf("hash","json","to","amount","fee","status")
                require(row.keys().asSequence().toSet()==strings+setOf("token"))
                require(strings.all{row.get(it) is String})
                require(row.get("token") is Boolean)
            }
            Entry(WalletSignedTron(row.getString("hash"),row.getString("json")),row.getString("to"),row.getString("amount"),row.getBoolean("token"),row.getString("fee"),row.getString("status")).also {
                if(strict) {
                    require(hashes.add(it.signed.hash))
                    // Check the embedded signed JSON without replacing its exact string.
                    PotSnapshotJson.parse(row.getString("json"))
                }
                validate(it)
            }
        }
    }
    private fun validate(e:Entry) {
        e.signed.validate();WalletTronAddress.canonical(e.to);WalletAmount.parseTransfer(e.amount,0);WalletAmount.parse(e.fee,0)
        require(e.status in setOf("unknown","submitted","confirmed","reverted","expired"))
    }
    fun add(signed:WalletSignedTron,draft:WalletTronDraft):Entry = nativeAdd(signed,draft)
    fun update(hash:String,status:String) = nativeUpdate(hash,status)
    /** Never broadcast or signing. Entries/JSON Strings are caller-owned copies and cannot be physically unread. */
    fun pending():List<Entry> = nativeSlot.useWalletSignedOutbox(nativeFamily,false,::nativeValidate) {raw->
        null to parseEntries(nativeRoot(raw),strict=true).filter {it.status=="unknown" || it.status=="submitted"}
    }
    private val nativeFamily:WalletControlFamily get()=WalletControlFamily.TRON_OUTBOX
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
    private fun nativeAdd(signed:WalletSignedTron,draft:WalletTronDraft):Entry =
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            signed.validate()
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val e=Entry(signed,draft.to,draft.amount.toString(),draft.token,draft.fee.toString(),"unknown");validate(e)
            val existing=old.firstOrNull {it.signed.hash==signed.hash}
            if(existing!=null) {
                require(existing.signed.json==signed.json)
                null to existing
            } else {
                check(old.none {it.status=="unknown" || it.status=="submitted"}) {"Сначала проверьте незавершённую операцию"}
                if(old.size>=200)throw VaultException(VaultError.FULL) // Never evict a signed native operation.
                root.getJSONArray("entries").put(JSONObject().put("hash",e.signed.hash).put("json",e.signed.json).put("to",e.to).put("amount",e.amount).put("token",e.token).put("fee",e.fee).put("status",e.status))
                nativeEncoded(root,e)
            }
        }
    /** «Пространства» payroll: the signed transfers of one payout, kept together or not at all - never
     * while an earlier Tron operation is unresolved; the same batch again (a lost answer) returns the kept rows. */
    fun addBatch(items:List<Pair<WalletSignedTron,WalletTronDraft>>):List<Entry> {
        require(items.isNotEmpty() && items.size<=200 && items.map { it.first.hash }.toSet().size==items.size)
        return nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val made=items.map { (signed,draft) -> signed.validate();Entry(signed,draft.to,draft.amount.toString(),draft.token,draft.fee.toString(),"unknown").also(::validate) }
            val kept=made.map { e -> old.firstOrNull { it.signed.hash==e.signed.hash } }
            if(kept.all { it!=null }) {
                for((e,k) in made.zip(kept))require(k!!.signed.json==e.signed.json)
                null to kept.map { it!! }
            } else {
                require(kept.all { it==null }) { "Часть выплаты уже сохранена: проверьте исходящие операции" }
                check(old.none {it.status=="unknown" || it.status=="submitted"}) {"Сначала проверьте незавершённую операцию"}
                if(old.size+made.size>400)throw VaultException(VaultError.FULL) // Never evict a signed native operation.
                for(e in made)root.getJSONArray("entries").put(JSONObject().put("hash",e.signed.hash).put("json",e.signed.json).put("to",e.to)
                    .put("amount",e.amount).put("token",e.token).put("fee",e.fee).put("status",e.status))
                nativeEncoded(root,made)
            }
        }
    }
    private fun nativeUpdate(hash:String,status:String) {
        require(status in setOf("unknown","submitted","confirmed","reverted","expired"))
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val index=old.indexOfFirst {it.signed.hash==hash};check(index>=0)
            if(old[index].status==status)null to Unit
            else {root.getJSONArray("entries").getJSONObject(index).put("status",status);nativeEncoded(root,Unit)}
        }
    }
    companion object {
        /** Exact native owning Slot only. */
        internal fun forNativeSlot(context:Context,slot:NativeAccountSlot):WalletTronOutbox =
            slot.withWalletPotJournalUse {
                val facade=WalletTronOutbox(slot)
                facade.entries();facade
            }
    }
}
