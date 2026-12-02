package com.skammessenger.wallet

import org.json.JSONObject
import com.skammessenger.history.*

/** Fixed public-metadata requests only. No account selector, seed, SDK topic grant,
 * pairing, signing, arbitrary family bytes, or implicit lease renewal. */
internal object NativeWalletCatalogPort {
    const val REQUEST_CHARS=8192
    const val REPLY_BYTES=131072
    private fun invalid():Nothing=throw VaultException(VaultError.INVALID)
    private fun text(o:JSONObject,k:String):String {
        val value=o.opt(k) as? String ?: invalid()
        demand(Charsets.UTF_8.newEncoder().canEncode(value),VaultError.INVALID)
        return value
    }
    private fun fields(o:JSONObject,expected:Set<String>)=demand(o.keys().asSequence().toSet()==expected,VaultError.INVALID)
    fun parseRequest(raw:String):JSONObject {
        demand(raw.length in 1..REQUEST_CHARS,VaultError.INVALID)
        return try {
            val o=JSONObject(raw);val op=text(o,"op")
            fields(o,when(op){
                "snapshot","restoreNative"->setOf("op")
                "select","removeEntry","removeConnection","hide","unhide"->setOf("op","id")
                "rename"->setOf("op","id","name")
                "putManual"->setOf("op","id","name","addresses")+(if(o.has("platform"))setOf("platform")else emptySet())
                "putSkam"->setOf("op","id","name","public")
                "saveBindings"->setOf("op","bindings")
                else->invalid()
            })
            if(o.has("id"))demand(text(o,"id").matches(Regex("[A-Za-z0-9:_-]{1,160}")),VaultError.INVALID)
            if(o.has("name"))WalletName.normalize(text(o,"name"))
            if(op=="putManual") {
                demand(text(o,"id").matches(Regex("manual:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")),VaultError.INVALID)
                if(o.has("platform"))demand(text(o,"platform") in setOf("Trust Wallet","MetaMask","Другой"),VaultError.INVALID)
                val a=o.getJSONObject("addresses");demand(a.length() in 1..6,VaultError.INVALID)
                for(code in a.keys()) {
                    val asset=WalletAsset.main.singleOrNull{it.name==code} ?: invalid()
                    WalletCatalog.canonical(asset,text(a,code))
                }
            }
            // A further SKAM wallet - its id names the account, its public accounts pass the schema's checks.
            if(op=="putSkam") { NativeWalletPublicSchema.skamAccount(text(o,"id"));NativeWalletPublicSchema.skamPublic(o.getJSONObject("public")) }
            if(op=="saveBindings") {
                val b=o.getJSONObject("bindings");demand(b.length()<=6,VaultError.INVALID)
                for(code in b.keys()) {
                    demand(WalletAsset.main.any{it.name==code},VaultError.INVALID)
                    demand(text(b,code).matches(Regex("[A-Za-z0-9:_-]{1,160}")),VaultError.INVALID)
                }
            }
            o
        }catch(e:VaultException){throw e}catch(_:Exception){invalid()}
    }
    fun parseReply(raw:ByteArray):JSONObject {
        demand(raw.size in 1..REPLY_BYTES,VaultError.INVALID)
        return try {NativeWalletAtomicSource.json(raw).also{NativeWalletPublicSchema.catalog(it)}}
        catch(_:Exception){invalid()}
    }
    /** A connection to an external wallet left in the list from before 2026-11-28 (Trust Wallet / MetaMask went): its rows
     * leave the list; the old connection record stays unread in the vault. */
    private fun removeConnection(c:WalletCatalog.Store,id:String) {
        val topic=c.list().firstOrNull{it.id==id}?.topic ?: throw WalletCatalog.RequestRefusal(VaultError.INVALID)
        demand(topic.matches(Regex("[0-9a-f]{64}")),VaultError.INVALID)
        c.removeTopic(topic)
    }
    /** Called only by the main broker after its original exact foreground guard. */
    fun perform(slot:NativeAccountSlot,raw:String):String {
        val request=parseRequest(raw);val c=WalletCatalog.forNativeSlot(slot)
        val id=if(request.has("id"))text(request,"id")else ""
        when(text(request,"op")) {
            "snapshot"->Unit
            "rename"->c.rename(id,text(request,"name"))
            "select"->c.selectPresent(id)
            "removeEntry"->c.removeEntry(id)
            "removeConnection"->removeConnection(c,id)
            "hide"->c.hide(id,true) // Folded under «Скрытые кошельки».
            "unhide"->c.hide(id,false)
            "putManual"->{
                val a=request.getJSONObject("addresses")
                c.putManual(WalletCatalog.Entry(id,text(request,"name"),if(request.has("platform"))text(request,"platform")else "Другой",a.keys().asSequence().associate{WalletAsset.valueOf(it) to text(a,it)},manual=true))
            }
            "saveBindings"->{val b=request.getJSONObject("bindings");c.saveBindings(b.keys().asSequence().associateWith{text(b,it)})}
            "putSkam"->c.putSkam(NativeWalletPublicSchema.skamAccount(id),text(request,"name"),NativeWalletPublicSchema.skamPublic(request.getJSONObject("public")))
            "restoreNative"->{
                val accounts=slot.withWalletPotJournalUse {
                    slot.history.withWalletControlFamily(slot.session,slot.account,WalletControlFamily.PUBLIC_ACCOUNTS) {
                        demand(it.isNotEmpty(),VaultError.UNAVAILABLE);WalletV2Accounts.parse(String(it,Charsets.UTF_8))
                    }
                }
                c.native(accounts) // Original authenticated PUBLIC_ACCOUNTS, never a remote DTO.
            }
        }
        val result=c.snapshot().toString();val bytes=result.toByteArray(Charsets.UTF_8)
        try{parseReply(bytes)}finally{bytes.fill(0)}
        return result
    }
}
