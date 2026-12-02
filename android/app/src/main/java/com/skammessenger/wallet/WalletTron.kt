package com.skammessenger.wallet

import com.google.protobuf.ByteString
import java.math.BigInteger
import java.security.MessageDigest
import org.json.JSONObject
import wallet.core.jni.AnyAddress
import wallet.core.jni.CoinType
import wallet.core.jni.proto.Tron

internal interface WalletTronRpc {fun call(method:String,body:JSONObject):JSONObject}
/** Which Tron network a client talks to: its node, its genesis block and its USDT contract. */
internal enum class WalletTronNet(val base:String,val genesis:String,val usdt:String,val title:String) {
    MAIN("https://api.trongrid.io","00000000000000001ebf88508a03865c71d452e25f4d51194196a1d22b6653dc",WalletPortfolio.TRON_USDT,"Tron TRC-20"),
    NILE(PotPolicy.RPC,PotPolicy.GENESIS,PotPolicy.TOKEN,"Tron Nile · тестовая сеть");
    companion object {
        /** A QA build pays salaries on the Nile testnet in test
         * USDT; a release pays on Tron itself. */
        fun payouts()=if(com.skammessenger.BuildConfig.QA_BUILD)NILE else MAIN
    }
}
internal class WalletTronNode(private val net:WalletTronNet=WalletTronNet.MAIN):WalletTronRpc {
    override fun call(method:String,body:JSONObject):JSONObject {
        require(method in setOf("getblockbynum","getnowblock","getaccount","getaccountresource","getchainparameters","triggerconstantcontract","broadcasttransaction","gettransactioninfobyid","gettransactionbyid",SOLID_INFO))
        // SOLID_INFO asks the solidity node: only what lies in a solidified block (never undone).
        val url=if(method==SOLID_INFO)net.base+"/walletsolidity/gettransactioninfobyid" else net.base+"/wallet/"+method
        return JSONObject(WalletHttp.read(url,body)).also{check(!it.has("Error")&&!it.has("error")){"Узел Tron отклонил запрос"}}
    }
}
internal object WalletTronAddress {
    fun canonical(value:String):String {
        System.loadLibrary("TrustWalletCore")
        val address=value.trim();require(address.matches(Regex("T[1-9A-HJ-NP-Za-km-z]{33}"))&&CoinType.TRON.validate(address)){"Неверный адрес Tron"}
        val decoded=wallet.core.jni.Base58.decode(address)
        require(decoded!=null&&decoded.size==21&&decoded[0]==0x41.toByte())
        require(decoded.drop(1).any{it!=0.toByte()}){"Нулевой адрес не допускается"}
        return address
    }
    fun hex(value:String)=wallet.core.jni.Base58.decode(canonical(value))!!.hex()
    fun word(value:String)=hex(value).drop(2).padStart(64,'0')
}
internal data class WalletTronDraft(val from:String,val to:String,val amount:BigInteger,val token:Boolean,
    val header:Tron.BlockHeader,val energyLimit:Long,val bandwidthReserve:Long,val createdAtElapsed:Long,
    val resourceQuote:WalletTronResourceQuote?=null,val availableNative:BigInteger?=null,
    /** The USDT contract a token transfer calls (its network's: WalletTronNet). */
    val usdt:String=WalletPortfolio.TRON_USDT) {
    val fee:BigInteger get()=BigInteger.valueOf(resourceQuote?.energyReserve?:energyLimit).add(BigInteger.valueOf(bandwidthReserve))
    val requiredNative:BigInteger get()=fee.add(if(token)BigInteger.ZERO else amount)
    val fundingGap:BigInteger get()=availableNative?.let{(requiredNative-it).max(BigInteger.ZERO)}?:BigInteger.ZERO
    init {
        require(availableNative==null||availableNative.signum()>=0)
        require(WalletTronNet.entries.any{it.usdt==usdt})
        resourceQuote?.let{require(it.feeLimit==energyLimit&&it.bandwidthReserve==bandwidthReserve)}
        WalletTronAddress.canonical(from);WalletTronAddress.canonical(to)
        require(amount.signum()>0&&amount<=WalletAmount.UINT256_MAX)
        if(!token)require(amount<=BigInteger.valueOf(Long.MAX_VALUE))
        require(energyLimit in 0..500_000_000L && bandwidthReserve in 0..50_000_000L && header.number>0 && header.timestamp>0 && createdAtElapsed>=0)
    }
    fun requireCurrent(now:Long){check(now>=createdAtElapsed&&now-createdAtElapsed<=90_000){"Расчёт Tron устарел. Проверьте перевод заново"}}
}
internal data class WalletSignedTron(val hash:String,val json:String) {
    fun validate(){
        require(hash.matches(Regex("[0-9a-f]{64}"))&&json.length<=16_384)
        val data=JSONObject(json);require(data.getString("txID")==hash)
        val hex=data.getString("raw_data_hex");require(hex.matches(Regex("[0-9a-fA-F]{2,8192}"))&&hex.length%2==0)
        require(MessageDigest.getInstance("SHA-256").digest(hex.hexBytes()).hex()==hash)
        val signatures=data.getJSONArray("signature");require(signatures.length()==1&&signatures.getString(0).matches(Regex("[0-9a-fA-F]{130}")))
        val raw=data.getJSONObject("raw_data");require(raw.getJSONArray("contract").length()==1)
        require(raw.getLong("expiration")>raw.getLong("timestamp"))
    }
}
internal fun String.hexBytes():ByteArray {require(length%2==0&&matches(Regex("[0-9a-fA-F]*")));return ByteArray(length/2){substring(it*2,it*2+2).toInt(16).toByte()}}
internal class WalletTronClient(private val rpc:WalletTronRpc=WalletTronNode(),private val net:WalletTronNet=WalletTronNet.MAIN) {
    companion object {
        const val GENESIS="00000000000000001ebf88508a03865c71d452e25f4d51194196a1d22b6653dc"
        /** A client of [net] through its own node. */
        fun of(net:WalletTronNet)=WalletTronClient(WalletTronNode(net),net)
    }
    fun checkNetwork(){check(rpc.call("getblockbynum",JSONObject().put("num",0)).getString("blockID")==net.genesis){"Узел подключён к другой сети Tron"}}
    private fun account(address:String)=rpc.call("getaccount",JSONObject().put("address",WalletTronAddress.canonical(address)).put("visible",true)).also{
        if(it.length()!=0)check(it.getString("address")==address){"Узел вернул чужой аккаунт"}
    }
    private fun balance(address:String)=account(address).opt("balance")?.toString()?.let{WalletAmount.parse(it,0)}?:BigInteger.ZERO
    private fun contract(address:String,selector:String,parameter:String):JSONObject {
        // Hex output makes Transfer-log addresses unambiguous; display metadata
        // keeps its existing Base58 format and validated short-lived cache.
        val hexOutput=selector=="transfer(address,uint256)"
        val result=rpc.call("triggerconstantcontract",JSONObject().put("owner_address",if(hexOutput)WalletTronAddress.hex(address)else address)
            .put("contract_address",if(hexOutput)WalletTronAddress.hex(net.usdt)else net.usdt)
            .put("function_selector",selector).put("parameter",parameter).put("visible",!hexOutput))
        check(result.getJSONObject("result").optBoolean("result",false)){"Контракт Tron отклонил запрос"};return result
    }
    /** The TRX balance of [address] in sun (payroll's review: the fees of every transfer together). */
    fun trxBalance(address:String):BigInteger { checkNetwork();return balance(address) }
    fun tokenBalance(address:String):BigInteger {
        check(WalletEvmAsset.abiNumber("0x"+contract(address,"decimals()","").getJSONArray("constant_result").getString(0))==BigInteger.valueOf(6)){"Точность USDT не совпала"}
        return WalletEvmAsset.abiNumber("0x"+contract(address,"balanceOf(address)",WalletTronAddress.word(address)).getJSONArray("constant_result").getString(0))
    }
    private fun parameters():Map<String,Long>{
        val array=rpc.call("getchainparameters",JSONObject()).getJSONArray("chainParameter")
        require(array.length() in 1..500)
        return (0 until array.length()).associate{val p=array.getJSONObject(it);p.getString("key") to p.optLong("value",0)}
    }
    private fun resources(address:String):WalletTronResources {
        val result=rpc.call("getaccountresource",JSONObject().put("address",address).put("visible",true))
        fun value(key:String):Long {
            if(!result.has(key))return 0 // Protobuf omits zero-valued fields.
            val raw=result.get(key).toString()
            require(raw.matches(Regex("[0-9]{1,19}"))){"Некорректные ресурсы Tron"}
            return raw.toLong().also{require(it>=0)}
        }
        fun available(limit:String,used:String)=WalletTronResourcePolicy.remaining(value(limit),value(used))
        return WalletTronResources(available("EnergyLimit","EnergyUsed"),available("NetLimit","NetUsed"),available("freeNetLimit","freeNetUsed"))
    }
    private fun simulate(from:String,to:String,amount:BigInteger):Long {
        val result=contract(from,"transfer(address,uint256)",WalletTronAddress.word(to)+amount.toString(16).padStart(64,'0'))
        WalletTronSimulation.requireUsdtTransfer(result,WalletTronAddress.hex(from),WalletTronAddress.hex(to),amount,WalletTronAddress.hex(net.usdt).drop(2))
        return result.getLong("energy_used").also{require(it in 1..5_000_000)}
    }
    private fun quote(units:Long,bytes:Int,params:Map<String,Long>,available:WalletTronResources,createsAccount:Boolean):WalletTronResourceQuote {
        val price=params["getEnergyFee"]?:error("Нет тарифа энергии")
        val bytePrice=params["getTransactionFee"]?:error("Нет тарифа bandwidth")
        fun creation(key:String)=if(createsAccount)params[key]?:error("Нет тарифа активации Tron")else 0L
        val result=WalletTronResourcePolicy.quote(units,price,bytes,bytePrice,available,
            creation("getCreateNewAccountFeeInSystemContract"),creation("getCreateAccountFee"),
            if(createsAccount)params["getCreateNewAccountBandwidthRate"]?:error("Нет тарифа активации Tron")else 1L,createsAccount)
        check(result.feeLimit<=(params["getMaxFeeLimit"]?:0)){"Расчёт комиссии слишком велик. Повторите позже"}
        return result
    }
    fun prepare(from:String,to:String,amount:BigInteger,token:Boolean,now:Long,requireFunds:Boolean=true):WalletTronDraft {
        val sender=WalletTronAddress.canonical(from);val recipient=WalletTronAddress.canonical(to)
        require(amount.signum()>0&&amount<=WalletAmount.UINT256_MAX)
        if(!token)require(amount<=BigInteger.valueOf(Long.MAX_VALUE))
        checkNetwork()
        val params=parameters()
        val units=if(token){
            check(tokenBalance(sender)>=amount){"Не хватает USDT"}
            WalletTronResourcePolicy.energyBudget(simulate(sender,recipient,amount))
        }else 0L
        val createsAccount=!token&&account(recipient).length()==0
        val available=resources(sender)
        val preliminary=quote(units,1,params,available,createsAccount)
        val block=rpc.call("getnowblock",JSONObject());val h=block.getJSONObject("block_header").getJSONObject("raw_data")
        fun bytes(key:String,n:Int):ByteString {val x=h.getString(key).hexBytes();require(x.size==n);return ByteString.copyFrom(x)}
        val header=Tron.BlockHeader.newBuilder().setTimestamp(h.getLong("timestamp")).setNumber(h.getLong("number"))
            .setTxTrieRoot(bytes("txTrieRoot",32)).setParentHash(bytes("parentHash",32)).setWitnessAddress(bytes("witness_address",21)).setVersion(h.getInt("version")).build()
        check(kotlin.math.abs(System.currentTimeMillis()-header.timestamp)<=120_000){"Узел Tron отстаёт или время телефона неверно"}
        val skeleton=WalletTronDraft(sender,recipient,amount,token,header,preliminary.feeLimit,0,now,usdt=net.usdt)
        val raw=WalletTronUnsigned.tronUnsigned(skeleton).getString("raw_data_hex")
        require(raw.length%2==0&&raw.matches(Regex("[0-9a-fA-F]+")))
        val fees=quote(units,WalletTronResourcePolicy.bandwidthBytes(raw.length/2),params,available,createsAccount)
        val availableBalance=balance(sender)
        val draft=skeleton.copy(bandwidthReserve=fees.bandwidthReserve,resourceQuote=fees,availableNative=availableBalance)
        check(!requireFunds || availableBalance>=draft.requiredNative){"Не хватает TRX: с учётом ресурсов нужно "+WalletAmount.format(draft.requiredNative,6)+" TRX"}
        return draft
    }
    fun recheck(draft:WalletTronDraft,now:Long){
        draft.requireCurrent(now);checkNetwork();require(draft.usdt==net.usdt){"Другая сеть Tron"}
        val reviewed=checkNotNull(draft.resourceQuote){"Проверьте комиссию Tron заново"}
        if(draft.token){
            check(tokenBalance(draft.from)>=draft.amount){"Баланс USDT изменился"}
            check(simulate(draft.from,draft.to,draft.amount)<=reviewed.energyUnits){"Расход энергии изменился. Проверьте перевод заново"}
        }
        val fresh=quote(reviewed.energyUnits,reviewed.bandwidthBytes,parameters(),resources(draft.from),!draft.token&&account(draft.to).length()==0)
        check(fresh.feeLimit<=draft.energyLimit&&fresh.reserve<=reviewed.reserve){"Ресурсы или комиссия Tron изменились. Проверьте перевод заново"}
        val required=BigInteger.valueOf(fresh.reserve).add(if(draft.token)BigInteger.ZERO else draft.amount)
        check(balance(draft.from)>=required){"Баланс TRX изменился"}
    }
    fun broadcast(signed:WalletSignedTron){
        signed.validate();checkNetwork()
        val result=rpc.call("broadcasttransaction",JSONObject(signed.json))
        check(result.optBoolean("result",false)&&result.getString("txid").equals(signed.hash,true)){"Узел не подтвердил приём. Проверьте сохранённую операцию"}
    }
    /** [expiration]: the signed transaction's own expiration (raw_data.expiration). A transaction the network has no record
     * of, while the chain's newest block is more than two minutes past that time, can never be included any more (a
     * validator refuses an expired one): "expired" - it took no funds, and new transfers are no longer held back by it.
     * The time is the chain's, never this phone's clock. */
    fun status(hash:String,expiration:Long?=null):String {
        require(hash.matches(Regex("[0-9a-f]{64}")));checkNetwork()
        val tx=rpc.call("gettransactioninfobyid",JSONObject().put("value",hash))
        if(tx.length()==0) {
            if(expiration==null || expiration<=0)return "unknown"
            val head=rpc.call("getnowblock",JSONObject()).getJSONObject("block_header").getJSONObject("raw_data").getLong("timestamp")
            if(head<=expiration+EXPIRED_MARGIN_MS)return "unknown"
            // Not in a block, and not known as a transaction at all: it is gone for good.
            return if(rpc.call("gettransactionbyid",JSONObject().put("value",hash)).length()==0)"expired" else "unknown"
        }
        check(tx.getString("id")==hash&&tx.getLong("blockNumber")>0)
        val result=tx.optJSONObject("receipt")?.optString("result","")?:""
        return if(result.isNotEmpty()&&result!="SUCCESS" || tx.optString("result","")=="FAILED")"reverted" else "confirmed"
    }
    /** For a settled record (payroll, review 2026-10-20): "confirmed"/"reverted" only from a solidified block, "expired" as
     * [status] says, else "unknown" - a block that may still be undone decides nothing. */
    fun finalStatus(hash:String,expiration:Long?):String {
        require(hash.matches(Regex("[0-9a-f]{64}")));checkNetwork()
        val solid=rpc.call(SOLID_INFO,JSONObject().put("value",hash))
        if(solid.length()>0) {
            check(solid.getString("id")==hash&&solid.getLong("blockNumber")>0)
            val result=solid.optJSONObject("receipt")?.optString("result","")?:""
            return if(result.isNotEmpty()&&result!="SUCCESS" || solid.optString("result","")=="FAILED")"reverted" else "confirmed"
        }
        return if(status(hash,expiration)=="expired")"expired" else "unknown"
    }
}
/** Whether [this] signed transaction is exactly one USDT transfer of [usdt]'s contract to [to] of [amount] (what the wallet
 * process claims about it is checked against the signed bytes themselves). */
internal fun WalletSignedTron.isUsdtTransfer(usdt:String,to:String,amount:BigInteger):Boolean = runCatching {
    validate()
    val contracts=JSONObject(json).getJSONObject("raw_data").getJSONArray("contract")
    val c=contracts.getJSONObject(0);val v=c.getJSONObject("parameter").getJSONObject("value")
    val data="a9059cbb"+WalletTronAddress.word(to)+amount.toString(16).padStart(64,'0')
    val signed=signedTransfer()
    contracts.length()==1 && c.getString("type")=="TriggerSmartContract" &&
        v.getString("contract_address").equals(WalletTronAddress.hex(usdt),true) && v.optLong("call_value",0)==0L &&
        v.getString("data").equals(data,true) &&
        // The same from the signed bytes themselves (the hash covers them, never the JSON beside them).
        signed.token.equals(WalletTronAddress.hex(usdt),true) && signed.data.equals(data,true) &&
        JSONObject(json).getJSONObject("raw_data").getLong("expiration")==signed.expiration
}.getOrDefault(false)
/** What the signed bytes (raw_data_hex, which the hash covers) say of a contract call: its contract, its call data and the
 * transaction's expiration. Only a plain TriggerSmartContract call without TRX or a TRC-10 token is read. */
internal class SignedTronCall(val token:String,val data:String,val expiration:Long)
internal fun WalletSignedTron.signedTransfer():SignedTronCall = with(PotWire) {
    validate()
    val r=parse(JSONObject(json).getString("raw_data_hex").hexBytes(),setOf(1,3,4,8,10,11,14,18))
    val c=parse(r.bytes(11),setOf(1,2,3,4,5));require(c.number(1)==31L)
    val a=parse(c.bytes(2),setOf(1,2));require(String(a.bytes(1),Charsets.US_ASCII)=="type.googleapis.com/protocol.TriggerSmartContract")
    val call=parse(a.bytes(2),setOf(1,2,3,4,5,6));require(call.number(3)==0L && !call.containsKey(5) && !call.containsKey(6))
    SignedTronCall(PotPolicy.hex(call.bytes(2)),PotPolicy.hex(call.bytes(4)),r.number(8).also { require(it>0) })
}
/** The solidity node's transaction record (WalletTronNode). */
internal const val SOLID_INFO="solidity:gettransactioninfobyid"
/** Two minutes past a transaction's expiration (about 40 blocks, well beyond Tron's solidification). */
internal const val EXPIRED_MARGIN_MS=120_000L
/** A signed Tron transaction's expiration (ms), or null. */
internal fun WalletSignedTron.expiration():Long?=runCatching { org.json.JSONObject(json).getJSONObject("raw_data").getLong("expiration") }.getOrNull()
internal object WalletTronSigner {
    fun sign(recovery:WalletRecovery,draft:WalletTronDraft,now:Long):WalletSignedTron {
        draft.requireCurrent(now)
        return WalletNativeCore.withWallet(recovery){wallet->
            check(wallet.getAddressForCoin(CoinType.TRON)==draft.from){"Кошелёк изменился"}
            val tx=Tron.Transaction.newBuilder().setBlockHeader(draft.header).setTimestamp(draft.header.timestamp)
                .setExpiration(draft.header.timestamp+300_000).setFeeLimit(draft.energyLimit)
            if(draft.token)tx.setTriggerSmartContract(Tron.TriggerSmartContract.newBuilder().setOwnerAddress(draft.from)
                .setContractAddress(draft.usdt).setCallValue(0)
                .setData(ByteString.copyFrom(("a9059cbb"+WalletTronAddress.word(draft.to)+draft.amount.toString(16).padStart(64,'0')).hexBytes())))
            else tx.setTransfer(Tron.TransferContract.newBuilder().setOwnerAddress(draft.from).setToAddress(draft.to).setAmount(WalletAmount.toLongExact(draft.amount)))
            val key=wallet.getKeyForCoin(CoinType.TRON).data()
            try{
                val output=WalletNativeCore.signWiped(Tron.SigningInput.newBuilder().setTransaction(tx).setPrivateKey(WalletNativeCore.keyField(key)).build(),CoinType.TRON,Tron.SigningOutput.parser())
                check(output.errorValue==0&&!output.id.isEmpty){"Не удалось подписать Tron"}
                WalletSignedTron(output.id.toByteArray().hex(),output.json).also{it.validate();check(WalletTronResourcePolicy.bandwidthBytes(JSONObject(it.json).getString("raw_data_hex").length/2)<=(draft.resourceQuote?.bandwidthBytes?:1_000)){"Размер операции превысил резерв комиссии"}}
            }finally{key.fill(0)}
        }
    }
}
