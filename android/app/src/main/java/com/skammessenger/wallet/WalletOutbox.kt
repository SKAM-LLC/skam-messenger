package com.skammessenger.wallet

import android.content.Context
import com.skammessenger.history.NativeAccountSlot
import com.skammessenger.history.WalletControlFamily
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.math.BigInteger

/** Signed transactions are saved before broadcast. Retrying uses the SAME bytes,
 * hash and nonce; a timeout must never silently create a new transfer.
 * No private keys or recovery material are stored here. Kept in the account slot's control family (the phone-wide
 * file under wallet-v1 went 2026-11-28; an old file stays unread).
 */
internal class WalletOutbox private constructor(private val network:WalletEvmNetwork,private val nativeSlot:NativeAccountSlot) {
    // dropped (2026-10-12): the account's confirmed nonce moved past this entry and it has no receipt; it can never be mined.
    private val states=setOf("unknown","submitted","confirmed","reverted","dropped")
    data class Entry(val hash:String,val raw:String,val from:String,val to:String,val amount:String,val maximumFee:String,val nonce:String,val ts:Long,val status:String,val asset:WalletEvmAsset)
    fun entries():List<Entry> = nativeEntries()
    internal fun snapshotBytes():ByteArray = nativeSnapshot()
    private fun parseEntries(root:JSONObject,strict:Boolean=false):List<Entry> {
        if(strict) {
            require(root.keys().asSequence().toSet()==setOf("version","entries"))
            val version=root.get("version")
            require(version is Int || version is Long || version is BigInteger)
            require(version.toString()=="1")
        }
        check(root.getInt("version")==1)
        val rows=root.getJSONArray("entries");check(rows.length()<=200)
        val hashes=HashSet<String>()
        return (0 until rows.length()).map { i ->
            val row=rows.getJSONObject(i)
            if(strict) {
                val strings=setOf("hash","raw","from","to","amount","maximumFee","nonce","status")
                val fields=strings+setOf("ts")+(if(row.has("asset"))setOf("asset") else emptySet())
                require(row.keys().asSequence().toSet()==fields)
                require(strings.all{row.get(it) is String})
                val ts=row.get("ts")
                require(ts is Int || ts is Long || ts is BigInteger)
                require(BigInteger(ts.toString()) in BigInteger.ZERO..BigInteger.valueOf(Long.MAX_VALUE))
                if(row.has("asset"))require(row.get("asset") is String)
            }
            Entry(row.getString("hash"),row.getString("raw"),row.getString("from"),row.getString("to"),row.getString("amount"),row.getString("maximumFee"),row.getString("nonce"),row.getLong("ts"),row.getString("status"),WalletEvmAsset.valueOf(row.optString("asset",WalletEvmAsset.native(network).name))).also {
                if(strict)require(hashes.add(it.hash))
                validate(it)
            }
        }
    }
    private fun validate(e:Entry) {
        require(e.asset.network==network)
        WalletSignedEvm(e.raw,e.hash).requireValid()
        require(e.hash.matches(Regex("0x[0-9a-f]{64}")) && e.raw.matches(Regex("0x[0-9a-f]{2,8192}")) && e.raw.length%2==0)
        require(e.from.matches(Regex("0x[0-9a-fA-F]{40}")) && e.to.matches(Regex("0x[0-9a-fA-F]{40}")))
        for(value in listOf(e.amount,e.maximumFee,e.nonce))WalletAmount.parse(value,0)
        require(e.status in states && e.ts>=0)
    }
    fun add(signed:WalletSignedEvm,draft:WalletEvmDraft):Entry = nativeAdd(signed,draft)
    fun update(hash:String,status:String) = nativeUpdate(hash,status)
    /** Never broadcast or signing. Entries/JSON Strings are caller-owned copies and cannot be physically unread. */
    fun pending():List<Entry> = nativeSlot.useWalletSignedOutbox(nativeFamily,false,::nativeValidate) {raw->
        null to parseEntries(nativeRoot(raw),strict=true).filter {it.status=="unknown" || it.status=="submitted"}
    }
    private val nativeFamily:WalletControlFamily get()=if(network==WalletEvmNetwork.ETHEREUM)WalletControlFamily.EVM_MAIN_OUTBOX else WalletControlFamily.EVM_TEST_OUTBOX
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
    private fun nativeAdd(signed:WalletSignedEvm,draft:WalletEvmDraft):Entry =
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            require(draft.asset.network==network)
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val e=Entry(signed.hash,signed.raw,draft.from,draft.to,draft.amount.toString(),draft.maximumFee.toString(),draft.nonce.toString(),System.currentTimeMillis(),"unknown",draft.asset);validate(e)
            val existing=old.firstOrNull {it.hash==signed.hash}
            if(existing!=null) {
                require(existing.raw==signed.raw)
                null to existing
            } else {
                check(old.none {it.status=="unknown" || it.status=="submitted"}) {"Сначала проверьте незавершённую операцию"}
                if(old.size>=200)throw VaultException(VaultError.FULL) // Never evict a signed native operation.
                root.getJSONArray("entries").put(JSONObject().put("hash",e.hash).put("raw",e.raw).put("from",e.from).put("to",e.to).put("amount",e.amount).put("maximumFee",e.maximumFee).put("nonce",e.nonce).put("ts",e.ts).put("status",e.status).put("asset",e.asset.name))
                nativeEncoded(root,e)
            }
        }
    private fun nativeUpdate(hash:String,status:String) {
        require(status in states)
        nativeSlot.useWalletSignedOutbox(nativeFamily,true,::nativeValidate) {raw->
            val root=nativeRoot(raw);val old=parseEntries(root,strict=true)
            val index=old.indexOfFirst {it.hash==hash};check(index>=0)
            if(old[index].status==status)null to Unit
            else {root.getJSONArray("entries").getJSONObject(index).put("status",status);nativeEncoded(root,Unit)}
        }
    }
    companion object {
        /** Exact native owning Slot only. */
        internal fun forNativeSlot(context:Context,slot:NativeAccountSlot,network:WalletEvmNetwork):WalletOutbox =
            slot.withWalletPotJournalUse {
                val facade=WalletOutbox(network,slot)
                facade.entries();facade
            }
    }
}
