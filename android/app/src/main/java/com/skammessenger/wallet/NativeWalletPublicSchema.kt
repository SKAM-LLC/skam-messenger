package com.skammessenger.wallet

import org.json.JSONObject
import com.skammessenger.history.*
import java.math.BigInteger
import java.security.MessageDigest

/** Strict legacy source schema only: does not rewrite bytes, import a wallet or authorize
 * account ownership. Unknown fields/unsupported states refuse rather than get discarded. */
internal object NativeWalletPublicSchema {
    private val id=Regex("[A-Za-z0-9:_-]{1,160}")
    private fun fields(row:JSONObject,required:Set<String>,optional:Set<String> =emptySet()){
        val keys=row.keys().asSequence().toSet();demand(keys.containsAll(required)&&keys.all{it in required||it in optional})
    }
    private fun string(row:JSONObject,name:String):String {demand(row.get(name) is String);return row.getString(name)}
    private fun name(value:String){demand(WalletName.normalize(value)==value)}
    fun catalog(root:JSONObject) {
        fields(root,setOf("entries"),setOf("selected","nativeHidden","giftBindings","hiddenIds"))
        if(root.has("nativeHidden"))demand(root.get("nativeHidden") is Boolean)
        val entries=root.getJSONArray("entries");demand(entries.length()<=100)
        val ids=mutableSetOf<String>();var native=false
        for(i in 0 until entries.length()){
            val r=entries.getJSONObject(i)
            fields(r,setOf("id","label","platform","addresses"),setOf("manual","topic","customLabel","account","public"))
            val key=string(r,"id");demand(key.matches(id)&&ids.add(key));name(string(r,"label"))
            val platform=string(r,"platform");demand(platform in setOf("SKAM","Trust Wallet","MetaMask","Другой"))
            if(r.has("manual"))demand(r.get("manual") is Boolean)
            if(r.has("customLabel"))name(string(r,"customLabel"))
            if(r.has("topic"))demand(string(r,"topic").matches(Regex("[0-9a-f]{64}")))
            val a=r.getJSONObject("addresses");demand(a.length() in 1..6)
            for(code in a.keys()){
                val asset=WalletAsset.main.singleOrNull{it.name==code} ?: throw VaultException(VaultError.CORRUPT)
                val address=string(a,code);demand(address==address.trim());WalletCatalog.canonical(asset,address)
            }
            if(key=="native"){
                native=true;demand(platform=="SKAM"&&!r.optBoolean("manual")&&!r.has("topic"))
                demand(a.keys().asSequence().toSet()==WalletAsset.main.map{it.name}.toSet())
            }
            // A further SKAM wallet of the phrase - "skam:<n>", its account n and its public accounts, whose
            // addresses are exactly the row's; nothing else carries either field.
            if(key.startsWith("skam:")||r.has("account")||r.has("public")){
                val n=skamAccount(key);demand(platform=="SKAM"&&!r.optBoolean("manual")&&!r.has("topic"))
                // The vault's own JSON reader gives whole numbers as BigInteger (as the dashboard's "v").
                val v=r.get("account");demand((v is Int||v is Long||v is BigInteger)&&v.toString()==n.toString())
                val p=skamPublic(r.getJSONObject("public"))
                demand(a.keys().asSequence().toSet()==WalletAsset.main.map{it.name}.toSet())
                for(asset in WalletAsset.main)demand(WalletCatalog.canonical(asset,a.getString(asset.name))==WalletCatalog.canonical(asset,asset.address(p)))
            }
        }
        // Existing topic refresh and hidden-native flows can leave a dangling selection.
        // Preserve it verbatim; membership is a UI fallback, not source corruption.
        if(root.has("selected"))demand(string(root,"selected").matches(id))
        // Hidden wallets - listed ids, never the native one.
        if(root.has("hiddenIds")){
            val h=root.getJSONArray("hiddenIds");demand(h.length() in 1..100)
            val seen=mutableSetOf<String>()
            for(i in 0 until h.length()){demand(h.get(i) is String);val v=h.getString(i);demand(v.matches(id)&&v!="native"&&seen.add(v)&&v in ids)}
        }
        demand(!(native&&root.optBoolean("nativeHidden")))
        if(root.has("giftBindings")){
            val bindings=root.getJSONObject("giftBindings")
            for(code in bindings.keys()){
                demand(WalletAsset.main.any{it.name==code});demand(string(bindings,code).matches(id))
                // Orphan targets are intentional after wallet removal. Never rebind or drop them.
            }
        }
    }
    /** n of a further SKAM wallet's id "skam:<n>" (1..19); refused otherwise. */
    fun skamAccount(id:String):Int {
        val n=Regex("skam:([1-9][0-9]?)").matchEntire(id)?.groupValues?.get(1)?.toIntOrNull()
        demand(n!=null&&n in 1..WalletRecovery.MAX_ACCOUNT);return n!!
    }
    /** A further SKAM wallet's public accounts as the catalogue keeps them (the same checks as the dashboard's). */
    fun skamPublic(o:JSONObject):WalletNativeCore.PublicAccounts {
        fields(o,setOf("ethereum","bitcoin","bitcoinTestnet","tron","bitcoinPublic"))
        val a=WalletNativeCore.PublicAccounts(string(o,"ethereum"),string(o,"bitcoin"),string(o,"bitcoinTestnet"),string(o,"tron"),string(o,"bitcoinPublic"))
        WalletAsset.main.forEach{demand(WalletCatalog.canonical(it,it.address(a))==it.address(a))}
        demand(a.bitcoinPublic.matches(Regex("zpub[1-9A-HJ-NP-Za-km-z]{107}")))
        demand(WalletBitcoinKeys.address(a.bitcoinPublic,0,0)==a.bitcoin)
        demand(a.bitcoinTestnet.length in 26..90)
        return a
    }
    fun publicJson(a:WalletNativeCore.PublicAccounts):JSONObject=JSONObject().put("ethereum",a.ethereum).put("bitcoin",a.bitcoin)
        .put("bitcoinTestnet",a.bitcoinTestnet).put("tron",a.tron).put("bitcoinPublic",a.bitcoinPublic)
    fun requireNativeAddresses(root:JSONObject,expected:WalletNativeCore.PublicAccounts){
        val rows=root.getJSONArray("entries")
        for(i in 0 until rows.length()){
            val row=rows.getJSONObject(i)
            if(row.getString("id")=="native"){
                val addresses=row.getJSONObject("addresses")
                for(asset in WalletAsset.main)demand(WalletCatalog.canonical(asset,addresses.getString(asset.name))==
                    WalletCatalog.canonical(asset,asset.address(expected)),VaultError.CONFLICT)
            }
        }
    }
    fun dashboard(root:JSONObject,digest:ByteArray,expected:WalletNativeCore.PublicAccounts) {
        fields(root,setOf("v","vault","ethereum","bitcoin","bitcoinTestnet","tron","bitcoinPublic"))
        val v=root.get("v");demand((v is Int||v is Long||v is BigInteger)&&v.toString()=="1")
        val hash=string(root,"vault");demand(hash.matches(Regex("[0-9a-f]{64}")))
        val actual=ByteArray(32){hash.substring(it*2,it*2+2).toInt(16).toByte()}
        try{demand(MessageDigest.isEqual(actual,digest),VaultError.CONFLICT)}finally{actual.fill(0)}
        val a=WalletNativeCore.PublicAccounts(string(root,"ethereum"),string(root,"bitcoin"),string(root,"bitcoinTestnet"),
            string(root,"tron"),string(root,"bitcoinPublic"))
        WalletAsset.main.forEach{demand(WalletCatalog.canonical(it,it.address(a))==it.address(a))}
        demand(a.bitcoinPublic.matches(Regex("zpub[1-9A-HJ-NP-Za-km-z]{107}")))
        demand(WalletBitcoinKeys.address(a.bitcoinPublic,0,0)==a.bitcoin)
        demand(a.bitcoinTestnet.length in 26..90)
        // Expected public material comes from the host's authenticated native recovery,
        // never an untrusted JS/RPC supplied account. Typed DTO itself is not an auth proof.
        demand(a==expected,VaultError.CONFLICT)
    }
}
