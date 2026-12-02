package com.skammessenger.wallet

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import com.skammessenger.history.*

/** Public addresses only, kept in the account slot's CATALOG family (forNativeSlot). */
internal object WalletCatalog {
    data class Entry(val id:String,val label:String,val platform:String,val addresses:Map<WalletAsset,String>,val topic:String?=null,val manual:Boolean=false) {
        val caption get()=label+" · "+platform+(if(manual)" · адрес вручную" else "")
    }
    fun canonical(asset:WalletAsset,address:String):String=when(asset){
        WalletAsset.BTC->WalletBitcoinKeys.recipient(address)
        WalletAsset.TRX,WalletAsset.USDT_TRON->WalletTronAddress.canonical(address)
        else->{require(asset in WalletAsset.main);WalletEthereum.address(address).also{require(it.drop(2).any{c->c!='0'}){"Нулевой адрес не допускается"}}}
    }
    private fun row(e:Entry):JSONObject {
        require(e.id.matches(Regex("[A-Za-z0-9:_-]{1,160}"))&&e.label.length in 1..60&&e.platform in setOf("SKAM","Trust Wallet","MetaMask","Другой"))
        require(e.addresses.isNotEmpty()&&e.addresses.size<=6)
        val addresses=JSONObject();e.addresses.forEach{(asset,address)->addresses.put(asset.name,canonical(asset,address))}
        val row=JSONObject().put("id",e.id).put("label",WalletName.normalize(e.label)).put("platform",e.platform).put("manual",e.manual).put("addresses",addresses)
        e.topic?.let{require(it.matches(Regex("[0-9a-f]{64}")));row.put("topic",it)}
        return row
    }
    private fun keepName(row:JSONObject,previous:JSONObject?):JSONObject=row.apply {
        previous?.optString("customLabel")?.takeIf{it.isNotEmpty()}?.let{put("customLabel",it)}
    }
    /** Expected request refusal, never a source/custody/lifecycle fault. */
    internal class RequestRefusal(val code:VaultError):IllegalArgumentException("Wallet catalogue: "+code.name)
    internal interface Source { fun <T> access(write:Boolean,block:(JSONObject)->T):T }
    internal fun validateNativeFrame(raw:ByteArray) {
        demand(raw.size<=131072,VaultError.FULL)
        if(raw.isEmpty())return // Explicit absent family in an existing authenticated manifest.
        try { NativeWalletPublicSchema.catalog(NativeWalletAtomicSource.json(raw)) }
        catch(e:VaultException){throw e}
        catch(_:Exception){throw VaultException(VaultError.CORRUPT)}
    }
    /** Exact original native Slot only. No Context, filesystem source, current-slot lookup,
     * system-auth substitution or SDK initialization. Store owns/wipes any replacement. */
    fun forNativeSlot(slot:NativeAccountSlot):Store=Store(object:Source {
        override fun <T> access(write:Boolean,block:(JSONObject)->T):T {
            val result=slot.useWalletCatalog(write) {raw->
                val data=if(raw.isEmpty())JSONObject().put("entries",JSONArray())else NativeWalletAtomicSource.json(raw)
                // Atomic business checks remain inside the transaction. Only their
                // explicit refusal returns as data, so no replacement or nativeFault
                // is produced. Decode/IO/authority/postcheck/cleanup faults still throw.
                val result=try {Result.success(block(data))}
                    catch(refused:RequestRefusal) {Result.failure<T>(refused)}
                val next=if(write && result.isSuccess)data.toString().toByteArray(Charsets.UTF_8)else null
                next to result
            }
            return result.getOrThrow() // Outside the original Store/root guards.
        }
    })
    internal class Store internal constructor(private val source:Source) {
        /** Owned public DTO only; still read through this exact source. */
        fun snapshot():JSONObject=source.access(false){JSONObject(it.toString())}
        fun list():List<Entry> = source.access(false){data->
            val rows=data.getJSONArray("entries");(0 until rows.length()).map{index->val r=rows.getJSONObject(index);val a=r.getJSONObject("addresses")
                Entry(r.getString("id"),r.optString("customLabel",r.getString("label")),r.getString("platform"),a.keys().asSequence().associate{WalletAsset.valueOf(it) to a.getString(it)},r.optString("topic").takeIf{it.isNotEmpty()},r.optBoolean("manual"))}
        }
        private fun putRow(data:JSONObject,e:Entry,replacement:JSONObject,manualOnly:Boolean=false){
            val old=data.getJSONArray("entries");val rows=JSONArray()
            for(i in 0 until old.length()){
                val previous=old.getJSONObject(i)
                if(previous.getString("id")==e.id){
                    if(manualOnly&&(!previous.optBoolean("manual")||previous.optString("topic").isNotEmpty()))
                        throw RequestRefusal(VaultError.INVALID)
                    keepName(replacement,previous)
                }else rows.put(previous)
            }
            if(rows.length()>=100)throw RequestRefusal(VaultError.FULL)
            rows.put(replacement);data.put("entries",rows);if(e.id=="native")data.remove("nativeHidden")
        }
        fun put(e:Entry){
            val replacement=row(e)
            source.access(true){data->putRow(data,e,replacement)}
        }
        /** Manual IPC intent only. The row-kind/collision check and replacement
         * share the original transaction; generic SDK/legacy refresh is unchanged. */
        fun putManual(e:Entry){
            require(e.manual&&e.topic==null&&e.id.matches(Regex("manual:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
            val replacement=row(e)
            source.access(true){data->putRow(data,e,replacement,manualOnly=true)}
        }
        /** Refresh a session atomically, preserving names of stable account IDs. */
        fun replaceTopic(topic:String,entries:List<Entry>){
            require(topic.matches(Regex("[0-9a-f]{64}")))
            require(entries.all{it.topic==topic} && entries.map{it.id}.distinct().size==entries.size)
            val replacements=entries.map{row(it)}
            source.access(true){data->
                val old=data.getJSONArray("entries");val rows=JSONArray();val previous=mutableMapOf<String,JSONObject>()
                for(i in 0 until old.length()){
                    val item=old.getJSONObject(i)
                    if(item.optString("topic")==topic)previous[item.getString("id")]=item else rows.put(item)
                }
                if(rows.length()+replacements.size>100)throw RequestRefusal(VaultError.FULL)
                val otherIds=(0 until rows.length()).map{rows.getJSONObject(it).getString("id")}.toSet()
                if(entries.any{it.id in otherIds})throw RequestRefusal(VaultError.CONFLICT)
                replacements.forEach{rows.put(keepName(it,previous[it.getString("id")]))}
                data.put("entries",rows)
            }
        }
        fun rename(id:String,value:String){
            val name=WalletName.normalize(value)
            source.access(true){data->
                val rows=data.getJSONArray("entries")
                val entry=(0 until rows.length()).map{rows.getJSONObject(it)}.firstOrNull{it.getString("id")==id}
                    ?:throw RequestRefusal(VaultError.INVALID)
                entry.put("customLabel",name)
            }
        }
        private fun removeRows(data:JSONObject,matches:(JSONObject)->Boolean){
            val rows=data.getJSONArray("entries");val next=JSONArray();val removed=mutableSetOf<String>()
            for(i in 0 until rows.length()){
                val row=rows.getJSONObject(i)
                if(matches(row))removed.add(row.getString("id"))else next.put(row)
            }
            data.put("entries",next)
            if(data.optString("selected") in removed)data.remove("selected")
            data.optJSONArray("hiddenIds")?.let{h->val keep=JSONArray();for(i in 0 until h.length())if(h.getString(i) !in removed)keep.put(h.getString(i))
                if(keep.length()==0)data.remove("hiddenIds")else data.put("hiddenIds",keep)}
            // Published gift addresses remain valid. Keep explicit orphan bindings; never
            // silently switch them to another wallet that happens to share the address.
        }
        fun removeTopic(topic:String){
            source.access(true){data->removeRows(data){it.optString("topic")==topic}}
        }
        fun removeEntry(id:String){
            source.access(true){data->
                val rows=data.getJSONArray("entries")
                val entry=(0 until rows.length()).map{rows.getJSONObject(it)}.firstOrNull{it.getString("id")==id}
                    ?:throw RequestRefusal(VaultError.INVALID)
                if(entry.optString("topic").isNotEmpty())throw RequestRefusal(VaultError.INVALID)
                removeRows(data){it.getString("id")==id}
                if(id=="native")data.put("nativeHidden",true)
            }
        }
        fun nativeHidden():Boolean=source.access(false){it.optBoolean("nativeHidden")}
        /** A listed wallet folded under «Скрытые кошельки» (never the account's own SKAM wallet). */
        fun hide(id:String,on:Boolean){source.access(true){data->
            val rows=data.getJSONArray("entries")
            if(id=="native"||(0 until rows.length()).none{rows.getJSONObject(it).getString("id")==id})throw RequestRefusal(VaultError.INVALID)
            val old=data.optJSONArray("hiddenIds")?:JSONArray();val next=JSONArray()
            for(i in 0 until old.length())if(old.getString(i)!=id)next.put(old.getString(i))
            if(on)next.put(id)
            if(next.length()==0)data.remove("hiddenIds")else data.put("hiddenIds",next)
        }}

        fun native(a:WalletNativeCore.PublicAccounts){
            put(Entry("native","Мой кошелёк","SKAM",WalletAsset.main.associateWith{it.address(a)}))
        }
        /** A further SKAM wallet of the phrase («skam:<n>»), its public accounts beside its addresses. A
         * wallet removed and made again comes back under the same id with the same addresses. */
        fun putSkam(account:Int,name:String,a:WalletNativeCore.PublicAccounts){
            val e=Entry("skam:$account",name,"SKAM",WalletAsset.main.associateWith{it.address(a)})
            val replacement=row(e).put("account",account).put("public",NativeWalletPublicSchema.publicJson(NativeWalletPublicSchema.skamPublic(NativeWalletPublicSchema.publicJson(a))))
            demand(NativeWalletPublicSchema.skamAccount(e.id)==account,VaultError.INVALID)
            source.access(true){data->putRow(data,e,replacement)}
        }
        fun selected():String?=source.access(false){it.optString("selected").takeIf{v->v.isNotEmpty()}}
        fun select(id:String){source.access(true){it.put("selected",id)}}
        /** Native current-row choice, unlike the retained legacy dangling choice.
         * Removal before this transaction must refuse without writing a selection. */
        fun selectPresent(id:String){source.access(true){data->
            val rows=data.getJSONArray("entries")
            if((0 until rows.length()).none{rows.getJSONObject(it).getString("id")==id})throw RequestRefusal(VaultError.INVALID)
            data.put("selected",id)
        }}
        fun saveBindings(bindings:Map<String,String>){source.access(true){it.put("giftBindings",JSONObject(bindings))}}
        fun bindings():Map<String,String> = source.access(false){data->val b=data.optJSONObject("giftBindings")?:JSONObject();b.keys().asSequence().associateWith{b.getString(it)}}
    }
}
